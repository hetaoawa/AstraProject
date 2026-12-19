package top.hetaoawa.astra.runtime;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

final class ApiObservations implements OutboundQueue.Observer {
  private final JdbcDirectory directory;
  private final JdbcHistory history;
  private final ConcurrentMap<BotId, BotSelfIdentity> identities = new ConcurrentHashMap<>();
  private static final int GROUP_CACHE_CAPACITY = 4096;
  private final SequencedMap<Identity, GroupSnapshots> groups =
      new LinkedHashMap<>(128, 0.75f, true);
  private final Map<String, Identity> relationRequests = new HashMap<>();
  private final Map<String, Identity> userSettings = new HashMap<>();
  private final Map<String, SnapshotRead> snapshotReads = new HashMap<>();

  // Membership changes detach the entire slot. Setting changes detach only its state.
  private static final class GroupSnapshots {
    StateGeneration generation = new StateGeneration();
    String knownBotMemberOpenid;
    GroupMuteSnapshot mute;
  }

  private static final class StateGeneration {
    BotGroupState state;
    final Map<String, Set<String>> pendingRoles = new HashMap<>();
  }

  private record SnapshotRead(GroupSnapshots slot, StateGeneration generation) {}

  private final ConcurrentMap<BotId, CompletableFuture<BotSelfIdentity>> identityRequests =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<StateGeneration, CompletableFuture<BotGroupState>> groupRequests =
      new ConcurrentHashMap<>();

  ApiObservations(JdbcDirectory directory, JdbcHistory history) {
    this.directory = directory;
    this.history = history;
  }

  Optional<GroupMuteSnapshot> cachedMuteSettings(BotId bot, String groupOpenid) {
    synchronized (groups) {
      var snapshots = groups.get(group(bot, groupOpenid));
      return Optional.ofNullable(snapshots == null ? null : snapshots.mute);
    }
  }

  BotSelf botSelf(BotId bot, PlatformApi api) {
    return botSelf(bot, api, () -> {});
  }

  BotSelf botSelf(BotId bot, PlatformApi api, Runnable active) {
    var moderation = api.moderation();
    return new BotSelf() {
      public BotSelfIdentity cached() {
        active.run();
        return snapshot(identities.getOrDefault(bot, emptyIdentity(bot)));
      }

      private BotSelfIdentity snapshot(BotSelfIdentity identity) {
        var states = new HashMap<String, BotGroupState>();
        synchronized (groups) {
          groups.forEach(
              (key, snapshots) -> {
                if (key.bot().equals(bot) && snapshots.generation.state != null)
                  states.put(key.value(), snapshots.generation.state);
              });
        }
        return new BotSelfIdentity(bot, identity.ready(), identity.api(), states);
      }

      public CompletionStage<BotSelfIdentity> identity() {
        active.run();
        return loadIfMissing(identityRequests, bot, this::cachedIdentity, this::refresh);
      }

      private BotSelfIdentity cachedIdentity() {
        var current = identities.getOrDefault(bot, emptyIdentity(bot));
        String id = current.userId();
        return id == null || id.isBlank() ? null : snapshot(current);
      }

      public CompletionStage<BotSelfIdentity> refresh() {
        active.run();
        return api.call("users_me.get", Map.of(), Map.of(), Map.of()).thenApply(r -> cached());
      }

      public CompletionStage<BotGroupState> groupState(String group) {
        active.run();
        if (group == null || group.isBlank()) return refreshGroupState(group);
        var key = group(bot, group);
        StateGeneration generation;
        synchronized (groups) {
          generation = snapshots(key).generation;
        }
        return loadIfMissing(
            groupRequests,
            generation,
            () -> {
              synchronized (groups) {
                var slot = groups.get(key);
                return slot != null && slot.generation == generation ? generation.state : null;
              }
            },
            () -> refreshGroupState(group));
      }

      public CompletionStage<BotGroupState> refreshGroupState(String group) {
        active.run();
        return moderation.botState(group);
      }
    };
  }

  private static <K, T> CompletionStage<T> loadIfMissing(
      ConcurrentMap<K, CompletableFuture<T>> pending,
      K key,
      Supplier<T> cached,
      Supplier<CompletionStage<T>> request) {
    T value = cached.get();
    if (value != null) return CompletableFuture.completedFuture(value);
    var result = new CompletableFuture<T>();
    var existing = pending.putIfAbsent(key, result);
    if (existing != null) return existing.minimalCompletionStage();

    try {
      // A request may have finished between the first cache read and the reservation.
      T latest = cached.get();
      var loading = latest == null ? request.get() : CompletableFuture.completedFuture(latest);
      loading.whenComplete(
          (loaded, failure) -> {
            pending.remove(key, result);
            if (failure == null) result.complete(loaded);
            else result.completeExceptionally(failure);
          });
    } catch (RuntimeException failure) {
      pending.remove(key, result);
      result.completeExceptionally(failure);
    }
    return result.minimalCompletionStage();
  }

  void observe(Event event) {
    observeReady(event);
    String type = event.data().platformType();
    if (event.chat().scene() == Scene.C2C
        && (type.equals("C2C_MSG_RECEIVE") || type.equals("C2C_MSG_REJECT"))) {
      synchronized (groups) {
        var user = new Identity(event.bot(), EntityType.USER, "user_openid", event.chat().id());
        userSettings.values().removeIf(user::equals);
        if (directory.find(user).isPresent())
          directory.upsert(user, Map.of("allow_proactive_msg", type.equals("C2C_MSG_RECEIVE")),
              type, Instant.now(), null, null, true);
      }
    }
    if (event.chat().scene() != Scene.GROUP) return;
    var key = group(event.bot(), event.chat().id());
    synchronized (groups) {
      switch (type) {
        case "GROUP_DEL_ROBOT", "GROUP_ADD_ROBOT" -> groups.remove(key);
        case "GROUP_BOT_PROACTIVE_MSG_CHANGE", "GROUP_BOT_RECV_SCOPE_CHANGE",
            "GROUP_BOT_PERMISSION_CHANGE" -> {
          var slot = snapshots(key);
          if (event.data().raw().get("bot_openid") instanceof String id && !id.isBlank())
            slot.knownBotMemberOpenid = id;
          slot.generation = new StateGeneration();
        }
        case "GROUP_MEMBER_ROLE_CHANGE" -> {
          var slot = groups.get(key);
          if (slot == null || !(event.data().raw().get("member_openid") instanceof String id)
              || id.isBlank()) return;
          if (id.equals(slot.knownBotMemberOpenid)
              || (slot.knownBotMemberOpenid == null && slot.generation.state != null))
            slot.generation = new StateGeneration();
          else if (slot.knownBotMemberOpenid == null)
            slot.generation.pendingRoles.values().forEach(targets -> targets.add(id));
        }
      }
    }
  }

  void observeReady(Event event) {
    if (event instanceof MetaEvent meta
        && event.data().platformType().equals("READY")
        && meta.details() != null)
      observeUser(
          event.bot(),
          meta.details().user(),
          event.data().occurredAt(),
          BotSelfIdentity.Source.READY);
  }

  private static BotSelfIdentity emptyIdentity(BotId bot) {
    return new BotSelfIdentity(bot, null, null, Map.of());
  }

  private void observeUser(
      BotId bot, PlatformMember user, Instant now, BotSelfIdentity.Source source) {
    if (user == null || user.id() == null || user.id().isBlank()) return;
    var profile = new BotSelfIdentity.UserProfile(user, now, source);
    identities.compute(
        bot,
        (ignored, current) -> {
          var old = current == null ? emptyIdentity(bot) : current;
          if (source == BotSelfIdentity.Source.READY) {
            if (old.ready() != null && !now.isAfter(old.ready().observedAt())) return old;
            return new BotSelfIdentity(bot, profile, old.api(), Map.of());
          }
          return new BotSelfIdentity(bot, old.ready(), profile, Map.of());
        });
  }

  private static Identity group(BotId bot, String id) {
    return new Identity(bot, EntityType.GROUP, "group_openid", id);
  }

  private static boolean groupPath(String[] path) {
    return path.length >= 4
        && path[0].isEmpty()
        && path[1].equals("v2")
        && path[2].equals("groups")
        && !path[3].isBlank();
  }

  private GroupSnapshots snapshots(Identity group) {
    var entry = groups.computeIfAbsent(group, ignored -> new GroupSnapshots());
    if (groups.size() > GROUP_CACHE_CAPACITY) groups.pollFirstEntry();
    return entry;
  }

  private void trackSnapshot(OutboundQueue.Job job) {
    var target = target(job);
    if (target != null) {
      synchronized (groups) {
        directory.trackRelation(target, job.id());
        if (relationRequests.putIfAbsent(job.id(), target) == null) {
          if (job.method().equals("GET") && target.type() == EntityType.USER)
            userSettings.put(job.id(), target);
        }
      }
    }
    if (!job.method().equals("GET")) return;
    String[] path = job.path().split("/", -1);
    if (path.length == 5
        && groupPath(path)
        && (path[4].equals("restrict_chat_setting") || path[4].equals("bot_state"))) {
      synchronized (groups) {
        snapshotReads.computeIfAbsent(job.id(), ignored -> {
          var slot = snapshots(target);
          if (path[4].equals("bot_state"))
            slot.generation.pendingRoles.put(job.id(), new HashSet<>());
          return new SnapshotRead(slot, slot.generation);
        });
      }
    }
  }

  private static Identity target(OutboundQueue.Job job) {
    String[] path = job.path().split("/", -1);
    if (path.length < 5 || !path[1].equals("v2") || path[3].isBlank()) return null;
    String id = URLDecoder.decode(path[3].replace("+", "%2B"), StandardCharsets.UTF_8);
    return switch (path[2]) {
      case "groups" -> group(job.bot(), id);
      case "users" -> new Identity(job.bot(), EntityType.USER, "user_openid", id);
      default -> null;
    };
  }

  public void checkRelation(ChatRef target) {
    requireAvailable(target.scene() == Scene.GROUP ? group(target.bot(), target.id())
        : new Identity(target.bot(), EntityType.USER, "user_openid", target.id()));
  }

  private void requireAvailable(Identity id) {
    if (directory.unavailable(id))
      throw new PlatformException("QQ relationship unavailable", 0, "RELATION_UNAVAILABLE", "", true, null);
  }

  public void check(OutboundQueue.Job job) {
    if (!job.method().equals("POST")
        || !job.path().matches("/v2/(groups|users)/[^/]+/(messages|stream_messages|files)")) return;
    requireAvailable(target(job));
    if (job.replySource() != null) checkRelation(job.replySource());
  }

  public void starting(OutboundQueue.Job job) {
    trackSnapshot(job);
  }

  public void before(OutboundQueue.Job job) {
    if (!history.enabled()) return;
    var event = outgoing(job, "outbound:" + job.id());
    if (event != null) {
      history.save(event, true);
      history.status(event.key(), "QUEUED");
    }
  }

  public void discard(OutboundQueue.Job job) {
    synchronized (groups) {
      var target = relationRequests.remove(job.id());
      if (target != null) directory.settleRelation(target, job.id(), () -> {});
      userSettings.remove(job.id());
      var read = snapshotReads.remove(job.id());
      if (read != null) read.generation().pendingRoles.remove(job.id());
    }
  }

  public void after(OutboundQueue.Job job, ApiResponse response, Throwable error) {
    complete(job, response, error, true, false);
  }

  @Override
  public void after(OutboundQueue.Job job, ApiResponse response, Throwable error,
      OutboundLimits.SwitchRead setting) {
    if (setting == null) after(job, response, error);
    else setting.observe(current -> complete(job, response, error, current, true));
  }

  private void complete(OutboundQueue.Job job, ApiResponse response, Throwable error,
      boolean currentSwitch, boolean sequenced) {
    Throwable cause = error;
    while (cause instanceof CompletionException && cause.getCause() != null)
      cause = cause.getCause();
    String state = cause == null ? "HTTP_ACCEPTED"
        : cause instanceof CancellationException ? "CANCELLED"
        : cause instanceof PlatformException p && !p.outcomeKnown() ? "OUTCOME_UNKNOWN" : "FAILED";
    try {
      synchronized (groups) {
        var target = relationRequests.remove(job.id());
        boolean staleSetting = target != null && target.type() == EntityType.USER
            && job.method().equals("GET") && userSettings.remove(job.id()) == null;
        String code = cause instanceof PlatformException p ? p.code() : null;
        Runnable apply = () -> {
          if (error != null) {
            if (currentSwitch || !QqErrorCodes.USER_REJECTED.equals(code)
                && !QqErrorCodes.GROUP_PROACTIVE_DISABLED.equals(code)) observeError(job, code, sequenced);
          } else if (!staleSetting && (currentSwitch || !job.method().equals("GET")))
            accept(job, response);
        };
        try {
          // A late send still has its own history, but cannot invalidate a new relationship.
          if (target == null || error == null && !job.method().equals("GET")) {
            if (target != null) directory.settleRelation(target, job.id(), () -> {});
            apply.run();
          } else directory.settleRelation(target, job.id(), apply);
        } finally {
          var read = snapshotReads.remove(job.id());
          if (read != null) read.generation().pendingRoles.remove(job.id());
        }
      }
    } finally {
      history.status(Keys.join("outbound", job.id()), state);
    }
  }

  private void loseRelation(Identity target) {
    directory.loseRelation(target);
    groups.remove(target);
  }

  private void observeError(OutboundQueue.Job job, String code, boolean sequenced) {
    String[] path = job.path().split("/", -1);
    var target = target(job);
    if (target == null || code == null) return;
    // Sequenced refusals invalidate cached values, not queries issued after the send.
    if (QqErrorCodes.USER_REJECTED.equals(code) && target.type() == EntityType.USER) {
      if (!sequenced) userSettings.values().removeIf(target::equals);
      if (directory.find(target).isPresent())
        directory.upsert(target, Map.of("allow_proactive_msg", false), "API:" + job.path(),
            Instant.now(), null, null, true);
    }
    if (QqErrorCodes.GROUP_PROACTIVE_DISABLED.equals(code)) {
      var slot = groups.get(target);
      if (slot != null) {
        if (sequenced) slot.generation.state = null;
        else slot.generation = new StateGeneration();
      }
    }
    if (target.type() == EntityType.USER) {
      boolean lookup = job.method().equals("GET") && path.length == 5 && path[4].equals("info");
      boolean send = job.method().equals("POST") && path.length == 5
          && Set.of("messages", "files", "stream_messages").contains(path[4]);
      if ((lookup || send) && (QqErrorCodes.NOT_FRIEND.contains(code)
          || QqErrorCodes.MISSING.equals(code)
          || QqErrorCodes.INVALID_QUERY.equals(code) && target.value().equals(job.query().get("user_id"))))
        loseRelation(target);
      return;
    }
    if (!groupPath(path)) return;
    if (QqErrorCodes.NOT_MEMBER.contains(code)) {
      loseRelation(target);
      return;
    }
    // The same err_code is also returned when a member-level resource is missing.
    if (QqErrorCodes.MISSING.equals(code)
        && job.method().equals("GET")
        && path.length == 5
        && path[4].equals("info")) {
      var group = target;
      synchronized (groups) {
        directory.dissolveGroup(group);
        groups.remove(group);
      }
    }
    if (("40064009".equals(code) || "40064010".equals(code))
        && job.method().equals("DELETE")
        && path.length == 6
        && path[4].equals("messages")
        && !path[5].isBlank())
      history.observeAlreadyRecalled(
          new ChatRef(
              job.bot(), Scene.GROUP, URLDecoder.decode(path[3], StandardCharsets.UTF_8), ""),
          URLDecoder.decode(path[5], StandardCharsets.UTF_8));
  }

  private MessageEvent outgoing(OutboundQueue.Job job, String messageId) {
    if (!job.method().equals("POST")
        || !(job.path().endsWith("/messages") || job.path().endsWith("/stream_messages")))
      return null;
    String[] p = job.path().split("/");
    if (p.length < 4) return null;
    Scene scene =
        p[1].equals("channels")
            ? Scene.CHANNEL
            : p[1].equals("dms")
                ? Scene.CHANNEL_DM
                : p.length > 4 && p[2].equals("groups") ? Scene.GROUP : Scene.C2C;
    String id = URLDecoder.decode(p[1].equals("v2") ? p[3] : p[2], StandardCharsets.UTF_8);
    var chat = new ChatRef(job.bot(), scene, id, scene == Scene.CHANNEL_DM ? id : "");
    var segments = segments(job);
    String text = QqJson.string(job.body().getOrDefault("content", job.body().get("content_raw")));
    return new MessageEvent(
        new EventData(
            Keys.join("outbound", job.id()),
            "API_MESSAGE_SENT",
            "",
            chat,
            null,
            Instant.now(),
            job.body()),
        new Message(
            messageId,
            "",
            text,
            segments,
            false,
            job.body(),
            QqMessageParser.parse(job.bot(), scene, job.body(), Keys.join("outbound", job.id()))));
  }

  private List<Message.Segment> segments(OutboundQueue.Job job) {
    var result = new ArrayList<Message.Segment>();
    job.body()
        .forEach(
            (key, value) -> {
              if (value != null) result.add(new Message.Segment(key, Map.of("value", value)));
            });
    job.files()
        .forEach(
            (field, file) ->
                result.add(
                    new Message.Segment(
                        "attachment",
                        Map.of(
                            "field",
                            field,
                            "filename",
                            file.name(),
                            "content_type",
                            file.contentType(),
                            "size",
                            file.data().length))));
    return List.copyOf(result);
  }

  void accept(OutboundQueue.Job job, ApiResponse response) {
    if (job.path().endsWith("/stream_messages")) {
      String mid = QqJson.string(response.data().get("id"));
      if (!mid.isBlank()) {
        var event = outgoing(job, mid);
        history.removeAttempt(Keys.join("outbound", job.id()), "outbound:" + job.id());
        history.saveStream(event, QqJson.string(job.body().getOrDefault("input_mode", "append")));
      }
    }
    String[] path = job.path().split("/");
    for (int i = 0; i < path.length; i++)
      path[i] = URLDecoder.decode(path[i].replace("+", "%2B"), StandardCharsets.UTF_8);
    Instant now = Instant.now();
    var data = response.data();
    if (job.method().equals("DELETE")
        && path.length >= 5
        && path[path.length - 2].equals("messages")) {
      Scene scene =
          path[1].equals("channels")
              ? Scene.CHANNEL
              : path[1].equals("dms")
                  ? Scene.CHANNEL_DM
                  : path.length == 6 && path[2].equals("groups") ? Scene.GROUP : Scene.C2C;
      String id = path[1].equals("v2") ? path[3] : path[2];
      history.recallSucceeded(
          new ChatRef(job.bot(), scene, id, scene == Scene.CHANNEL_DM ? id : ""),
          path[path.length - 1],
          now,
          Keys.join("outbound", job.id()));
    }
    if (job.method().equals("POST") && job.path().endsWith("/messages") && path.length >= 4) {
      Scene scene =
          path[1].equals("channels")
              ? Scene.CHANNEL
              : path[1].equals("dms")
                  ? Scene.CHANNEL_DM
                  : path.length > 4 && path[2].equals("groups") ? Scene.GROUP : Scene.C2C;
      String id = path[1].equals("v2") ? path[3] : path[2];
      String mid = QqJson.string(data.get("id"));
      if (mid.isBlank()) return;
      var chat = new ChatRef(job.bot(), scene, id, scene == Scene.CHANNEL_DM ? id : "");
      String text = QqJson.string(job.body().get("content"));
      List<Message.Segment> segments = segments(job);
      var observed = new LinkedHashMap<>(job.body());
      observed.putAll(data);
      history.removeAttempt(Keys.join("outbound", job.id()), "outbound:" + job.id());
      history.save(
          new MessageEvent(
              new EventData(
                  Keys.join("outbound", job.id()),
                  "API_MESSAGE_SENT",
                  "",
                  chat,
                  null,
                  now,
                  job.body()),
              new Message(
                  mid,
                  QqEventCodec.index(data),
                  text,
                  segments,
                  false,
                  observed,
                  QqMessageParser.parse(
                      job.bot(), scene, observed, Keys.join("outbound", job.id())))),
          true);
    }
    if (path.length == 3 && path[1].equals("channels") && job.method().equals("PATCH"))
      directory.upsert(
          new Identity(job.bot(), EntityType.CHANNEL, "channel_id", path[2]),
          data,
          "API:" + job.path(),
          now,
          null,
          null,
          true);
    if (path.length == 4
        && path[1].equals("guilds")
        && path[3].equals("channels")
        && job.method().equals("POST")) {
      String channel = QqJson.string(data.get("id"));
      if (!channel.isBlank())
        directory.upsert(
            new Identity(job.bot(), EntityType.CHANNEL, "channel_id", channel),
            data,
            "API:" + job.path(),
            now,
            null,
            null,
            true);
    }
    if (!job.method().equals("GET")) return;
    if (path.length == 5
        && path[1].equals("v2")
        && path[2].equals("users")
        && path[4].equals("info"))
      directory.upsert(
          new Identity(job.bot(), EntityType.USER, "user_openid", path[3]),
          data,
          "API:" + job.path(),
          now,
          QqJson.string(data.get("union_openid")),
          null,
          true);
    if (path.length == 3 && path[1].equals("users") && path[2].equals("@me")) {
      String user = QqJson.string(data.get("id"));
      if (!user.isBlank()) {
        observeUser(
            job.bot(),
            QqMessageParser.member(job.bot(), Scene.SYSTEM, data, Map.of()),
            now,
            BotSelfIdentity.Source.USERS_ME);
        directory.upsert(
            new Identity(job.bot(), EntityType.USER, "guild_user_id", user),
            data,
            "API:" + job.path(),
            now,
            null,
            null,
            true);
      }
    }
    if (path.length >= 5 && path[1].equals("v2") && path[2].equals("groups")) {
      var chat = new ChatRef(job.bot(), Scene.GROUP, path[3], "");
      if (path.length == 5 && path[4].equals("info")) {
        var fields = new LinkedHashMap<>(data);
        fields.put("name", data.get("group_name"));
        fields.put("group_info_updated_at", now.toEpochMilli());
        directory.upsert(
            new Identity(job.bot(), EntityType.GROUP, "group_openid", path[3]),
            fields,
            "API:" + job.path(),
            now,
            QqJson.string(data.get("union_group_openid")),
            null,
            true);
      }
      if (path[4].equals("members")) {
        if (path.length == 6) member(job.bot(), chat, "member_openid", data, path[5], now);
        else
          for (var m : list(data, "members")) member(job.bot(), chat, "member_openid", m, "", now);
      }
      if (path.length == 5
          && (path[4].equals("restrict_chat_setting") || path[4].equals("bot_state"))) {
        var key = group(job.bot(), path[3]);
        synchronized (groups) {
          var read = snapshotReads.remove(job.id());
          if (read == null) return;
          var targets = read.generation().pendingRoles.remove(job.id());
          var slot = read.slot();
          if (groups.get(key) != slot || directory.unavailable(key)) return;
          if (path[4].equals("restrict_chat_setting")) {
            slot.mute = GroupMuteSnapshot.from(path[3], data, now);
          } else if (slot.generation == read.generation()) {
            var state = BotGroupState.from(path[3], data, now);
            String id = state.memberOpenid();
            boolean identified = id != null && !id.isBlank();
            if (identified) slot.knownBotMemberOpenid = id;
            if (!targets.isEmpty() && (!identified || targets.contains(id)))
              slot.generation = new StateGeneration();
            else slot.generation.state = state;
          }
        }
      }
    }
    if (path.length >= 3 && path[1].equals("guilds")) {
      String guild = path[2];
      if (path.length == 3)
        directory.upsert(
            new Identity(job.bot(), EntityType.GUILD, "guild_id", guild),
            data,
            "API:" + job.path(),
            now,
            null,
            null,
            true);
      if (path.length >= 4 && path[3].equals("members")) {
        var chat = new ChatRef(job.bot(), Scene.SYSTEM, guild, guild);
        if (path.length == 5) member(job.bot(), chat, "guild_user_id", data, path[4], now);
        else for (var m : list(data, "items")) member(job.bot(), chat, "guild_user_id", m, "", now);
      }
      if (path.length == 4 && path[3].equals("channels"))
        for (var c : list(data, "items")) {
          String id = QqJson.string(c.get("id"));
          if (!id.isBlank())
            directory.upsert(
                new Identity(job.bot(), EntityType.CHANNEL, "channel_id", id),
                c,
                "API:" + job.path(),
                now,
                null,
                null,
                true);
        }
    }
    if (path.length == 3 && path[1].equals("channels"))
      directory.upsert(
          new Identity(job.bot(), EntityType.CHANNEL, "channel_id", path[2]),
          data,
          "API:" + job.path(),
          now,
          null,
          null,
          true);
    if (job.path().equals("/users/@me/guilds"))
      for (var g : list(data, "items")) {
        String id = QqJson.string(g.get("id"));
        if (!id.isBlank())
          directory.upsert(
              new Identity(job.bot(), EntityType.GUILD, "guild_id", id),
              g,
              "API:" + job.path(),
              now,
              null,
              null,
              true);
      }
  }

  private void member(
      BotId bot,
      ChatRef chat,
      String kind,
      Map<String, Object> data,
      String fallback,
      Instant now) {
    var user = data.get("user") instanceof Map<?, ?> ? QqJson.object(data.get("user")) : data;
    String id =
        QqJson.string(
            user.getOrDefault(kind.equals("member_openid") ? "member_openid" : "id", fallback));
    if (id.isBlank()) return;
    var fields = new LinkedHashMap<>(user);
    for (String field : List.of("nick", "roles", "joined_at", "member_role"))
      if (data.containsKey(field)) fields.put(field, data.get(field));
    directory.upsert(
        new Identity(bot, EntityType.USER, kind, id),
        fields,
        "API:member",
        now,
        QqJson.string(user.get("union_openid")),
        chat,
        true);
  }

  private List<Map<String, Object>> list(Map<String, Object> data, String key) {
    Object value = data.get(key);
    if (value == null && data.get("data") instanceof Map<?, ?> nested) value = nested.get(key);
    return value instanceof List<?> list ? list.stream().map(QqJson::object).toList() : List.of();
  }
}
