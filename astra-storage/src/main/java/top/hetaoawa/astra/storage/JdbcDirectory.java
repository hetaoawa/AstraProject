package top.hetaoawa.astra.storage;

import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;

public final class JdbcDirectory implements Directory, ObservationStore {
  private static final String LOST_SOURCE = "API:RELATION_LOST";
  private static final String DISSOLVED_SOURCE = "API:GROUP_DISSOLVED";
  private static final int PROFILE_CACHE_CAPACITY = 10_000;
  private static final int MEMBER_CACHE_CAPACITY = 20_000;
  private static final int UNION_CACHE_CAPACITY = 10_000;
  private static final int IDENTITY_LOCK_COUNT = 64;
  private static final Duration DEFAULT_LAST_SEEN_WRITE_INTERVAL = Duration.ofMinutes(5);
  private static final CachedProfile ABSENT_PROFILE = new CachedProfile(null, "", Long.MIN_VALUE);

  private record CachedProfile(Profile profile, String displayName, long persistedLastSeen) {}

  private record CachedMember(
      String chatKey,
      boolean active,
      Map<String, Object> fields,
      String source,
      long lastSeen,
      long persistedLastSeen) {}

  private record CachedUnion(String scope, String entityType, String unionId) {}

  private final JdbcDatabase db;
  private final Map<BotId, BotPolicy> policies = new HashMap<>();
  private final long lastSeenWriteIntervalMillis;
  private final Map<String, CachedProfile> profileCache = boundedCache(PROFILE_CACHE_CAPACITY);
  private final Map<String, CachedMember> memberCache = boundedCache(MEMBER_CACHE_CAPACITY);
  private final Map<String, CachedUnion> unionCache = boundedCache(UNION_CACHE_CAPACITY);
  private final ReentrantLock[] identityLocks = new ReentrantLock[IDENTITY_LOCK_COUNT];

  public JdbcDirectory(JdbcDatabase db, List<BotPolicy> list) {
    this(db, list, DEFAULT_LAST_SEEN_WRITE_INTERVAL);
  }

  public JdbcDirectory(JdbcDatabase db, List<BotPolicy> list, Duration lastSeenWriteInterval) {
    this.db = db;
    list.forEach(p -> policies.put(p.bot(), p));
    Arrays.setAll(identityLocks, ignored -> new ReentrantLock());
    this.lastSeenWriteIntervalMillis =
        lastSeenWriteInterval == null || lastSeenWriteInterval.isNegative()
            ? 0L
            : lastSeenWriteInterval.toMillis();
  }

  private static <V> Map<String, V> boundedCache(int maxSize) {
    return Collections.synchronizedMap(
        new LinkedHashMap<>(256, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
            return size() > maxSize;
          }
        });
  }

  private static String displayNameOf(Map<String, Object> fields) {
    return text(fields.getOrDefault(
            "username",
            fields.getOrDefault(
                "name", fields.getOrDefault("group_name", fields.getOrDefault("nick", "")))))
        .toLowerCase(Locale.ROOT);
  }

  private Profile profile(java.sql.ResultSet r) throws java.sql.SQLException {
    return new Profile(
        JsonSupport.read(r.getString("identity_json"), Identity.class),
        JsonSupport.map(r.getString("fields_json")),
        r.getString("source"),
        Instant.ofEpochMilli(r.getLong("first_seen")),
        Instant.ofEpochMilli(r.getLong("last_seen")),
        r.getInt("complete_flag") != 0);
  }

  public Optional<Profile> find(Identity id) {
    return stored(id).filter(p -> !excluded(p));
  }

  private static int lockIndex(Identity id) {
    return Math.floorMod(id.hashCode(), IDENTITY_LOCK_COUNT);
  }

  private Optional<CachedProfile> storedEntry(Identity id) {
    String key = id.key();
    CachedProfile cached = profileCache.get(key);
    if (cached == null) {
      var lock = identityLocks[lockIndex(id)];
      lock.lock();
      try {
        cached = profileCache.get(key);
        if (cached == null) {
          cached =
              db.jdbc
                  .query(
                      "SELECT * FROM astra_profiles WHERE identity_key=?",
                      (r, n) -> profile(r),
                      key)
                  .stream()
                  .findFirst()
                  .map(
                      p ->
                          new CachedProfile(p, displayNameOf(p.fields()), p.lastSeen().toEpochMilli()))
                  .orElse(ABSENT_PROFILE);
          profileCache.put(key, cached);
        }
      } finally {
        lock.unlock();
      }
    }
    return cached == ABSENT_PROFILE ? Optional.empty() : Optional.of(cached);
  }

  private Optional<Profile> stored(Identity id) {
    return storedEntry(id).map(CachedProfile::profile);
  }

  private static boolean excluded(Profile profile) {
    return DISSOLVED_SOURCE.equals(profile.source()) || LOST_SOURCE.equals(profile.source());
  }

  public boolean unavailable(Identity id) {
    return stored(id).map(JdbcDirectory::excluded).orElse(false);
  }

  public boolean isGroupDissolved(Identity id) {
    return id.type() == EntityType.GROUP
        && stored(id).map(p -> DISSOLVED_SOURCE.equals(p.source())).orElse(false);
  }

  private boolean groupUnavailable(ChatRef chat) {
    return chat.scene() == Scene.GROUP && unavailable(groupIdentity(chat));
  }

  private static Identity groupIdentity(ChatRef chat) {
    return new Identity(chat.bot(), EntityType.GROUP, "group_openid", chat.id());
  }

  /** Retains only a durable exclusion marker so late observations cannot recreate the group. */
  public void dissolveGroup(Identity id) {
    if (id.type() != EntityType.GROUP || !id.kind().equals("group_openid"))
      throw new IllegalArgumentException("Expected group_openid group identity");
    clearRelation(id, DISSOLVED_SOURCE);
  }

  // Only in-flight requests retain a generation. Recovery and loss detach the current generation.
  private final Map<Identity, Set<String>> relationRequests = new HashMap<>();

  public synchronized void trackRelation(Identity id, String request) {
    relationRequests.computeIfAbsent(id, ignored -> new HashSet<>()).add(request);
  }

  public synchronized void settleRelation(Identity id, String request, Runnable current) {
    var generation = relationRequests.get(id);
    if (generation == null || !generation.remove(request)) return;
    if (generation.isEmpty()) relationRequests.remove(id);
    current.run();
  }

  public void loseRelation(Identity id) {
    clearRelation(id, LOST_SOURCE);
  }

  private synchronized void clearRelation(Identity id, String marker) {
    relationRequests.remove(id);
    var lock = identityLocks[lockIndex(id)];
    lock.lock();
    try {
      if (!isGroupDissolved(id)) clearRelationLocked(id, marker);
    } finally {
      lock.unlock();
    }
  }

  private void clearRelationLocked(Identity id, String marker) {
    Scene scene = id.type() == EntityType.GROUP ? Scene.GROUP : Scene.C2C;
    String chatKey = new ChatRef(id.bot(), scene, id.value(), "").key();
    var oldEntry = storedEntry(id);
    long now = System.currentTimeMillis();
    long first = oldEntry.map(e -> e.profile().firstSeen().toEpochMilli()).orElse(now);
    long last =
        oldEntry.map(e -> Math.max(now, e.profile().lastSeen().toEpochMilli())).orElse(now);
    db.transaction.executeWithoutResult(
        tx -> {
          if (oldEntry.isEmpty())
            db.jdbc.update(
                "INSERT INTO astra_profiles(identity_key,bot_key,entity_type,identity_json,"
                    + "fields_json,display_name,source,first_seen,last_seen,complete_flag)"
                    + " VALUES(?,?,?,?,'{}','',?,?,?,0)",
                id.key(),
                id.bot().key(),
                id.type().name(),
                JsonSupport.write(id),
                marker,
                first,
                last);
          else
            db.jdbc.update(
                "UPDATE astra_profiles SET fields_json='{}',display_name='',source=?,"
                    + "last_seen=?,complete_flag=0 WHERE identity_key=?",
                marker,
                last,
                id.key());
          db.jdbc.update("DELETE FROM astra_reply_contexts WHERE chat_key=? AND rejected=0", chatKey);
          db.jdbc.update("DELETE FROM astra_group_reply_policy WHERE chat_key=?", chatKey);
          db.jdbc.update("DELETE FROM astra_members WHERE chat_key=?", chatKey);
          db.jdbc.update("DELETE FROM astra_union_links WHERE identity_key=?", id.key());
        });
    Profile cleared =
        new Profile(
            id,
            Map.of(),
            marker,
            Instant.ofEpochMilli(first),
            Instant.ofEpochMilli(last),
            false);
    profileCache.put(id.key(), new CachedProfile(cleared, "", last));
    unionCache.remove(id.key());
    synchronized (memberCache) {
      memberCache.values().removeIf(m -> chatKey.equals(m.chatKey()));
    }
  }

  public Page<Profile> search(BotId bot, EntityType type, String name, int offset, int limit) {
    validatePage(offset, limit);
    var args = new ArrayList<Object>(List.of(bot.key(), type.name(), DISSOLVED_SOURCE, LOST_SOURCE));
    String sql = "SELECT * FROM astra_profiles WHERE bot_key=? AND entity_type=? AND source NOT IN (?,?)";
    if (name != null && !name.isBlank()) {
      sql += " AND display_name LIKE ? ESCAPE '#'";
      args.add(
          "%"
              + name.toLowerCase(Locale.ROOT)
                  .replace("#", "##")
                  .replace("%", "#%")
                  .replace("_", "#_")
              + "%");
    }
    sql += " ORDER BY identity_key LIMIT ? OFFSET ?";
    args.add(limit + 1);
    args.add(offset);
    return page(db.jdbc.query(sql, (r, n) -> profile(r), args.toArray()), offset, limit);
  }

  public Page<Profile> members(ChatRef chat, int offset, int limit) {
    validatePage(offset, limit);
    if (groupUnavailable(chat)) return new Page<>(List.of(), offset, limit, false);
    return page(
        db.jdbc.query(
            "SELECT p.* FROM astra_profiles p JOIN astra_members m ON p.identity_key=m.member_key"
                + " WHERE m.chat_key=? AND m.active_flag=1 ORDER BY p.identity_key LIMIT ? OFFSET"
                + " ?",
            (r, n) -> profile(r),
            chat.key(),
            limit + 1,
            offset),
        offset,
        limit);
  }

  public Page<MemberRelation> relationships(ChatRef chat, boolean inactive, int offset, int limit) {
    validatePage(offset, limit);
    if (groupUnavailable(chat)) return new Page<>(List.of(), offset, limit, false);
    return page(
        db.jdbc.query(
            "SELECT * FROM astra_members WHERE chat_key=?"
                + (inactive ? "" : " AND active_flag=1")
                + " ORDER BY member_key LIMIT ? OFFSET ?",
            (r, n) ->
                new MemberRelation(
                    JsonSupport.read(r.getString("chat_json"), ChatRef.class),
                    JsonSupport.read(r.getString("member_json"), Identity.class),
                    JsonSupport.map(r.getString("fields_json")),
                    r.getString("source"),
                    Instant.ofEpochMilli(r.getLong("last_seen")),
                    r.getInt("active_flag") != 0,
                    false),
            chat.key(),
            limit + 1,
            offset),
        offset,
        limit);
  }

  public Page<Profile> related(Identity id, int offset, int limit) {
    validatePage(offset, limit);
    if (unavailable(id)) return new Page<>(List.of(), offset, limit, false);
    var policy = policies.get(id.bot());
    if (policy == null
        || !policy.unionEnabled()
        || policy.unionScope() == null
        || policy.unionScope().isBlank()) return new Page<>(List.of(), offset, limit, false);
    var union =
        db.jdbc.query(
            "SELECT union_id FROM astra_union_links WHERE identity_key=? AND scope_name=?",
            (r, n) -> r.getString(1),
            id.key(),
            policy.unionScope());
    if (union.isEmpty()) return new Page<>(List.of(), offset, limit, false);
    Set<String> allowed = new HashSet<>();
    policies.values().stream()
        .filter(p -> p.unionEnabled() && Objects.equals(p.unionScope(), policy.unionScope()))
        .forEach(p -> allowed.add(p.bot().key()));
    var rows =
        db
            .jdbc
            .query(
                "SELECT p.* FROM astra_profiles p JOIN astra_union_links u ON"
                    + " p.identity_key=u.identity_key WHERE u.scope_name=? AND u.entity_type=? AND"
                    + " u.union_id=? AND p.source<>? ORDER BY p.identity_key",
                (r, n) -> profile(r),
                policy.unionScope(),
                id.type().name(),
                union.getFirst(),
                DISSOLVED_SOURCE)
            .stream()
            .filter(p -> allowed.contains(p.identity().bot().key()))
            .skip(offset)
            .limit(limit + 1)
            .toList();
    return page(rows, offset, limit);
  }

  public Map<String, Object> metadata(String plugin, Identity id) {
    return db
        .jdbc
        .query(
            "SELECT fields_json FROM astra_metadata WHERE plugin_id=? AND identity_key=?",
            (r, n) -> JsonSupport.map(r.getString(1)),
            plugin,
            id.key())
        .stream()
        .findFirst()
        .orElse(Map.of());
  }

  public void metadata(String plugin, Identity id, Map<String, Object> values) {
    db.transaction.executeWithoutResult(
        tx -> {
          int count =
              db.jdbc.update(
                  "UPDATE astra_metadata SET fields_json=? WHERE plugin_id=? AND identity_key=?",
                  JsonSupport.write(values),
                  plugin,
                  id.key());
          if (count == 0)
            db.jdbc.update(
                "INSERT INTO astra_metadata(plugin_id,identity_key,fields_json) VALUES(?,?,?)",
                plugin,
                id.key(),
                JsonSupport.write(values));
        });
  }

  public void upsert(
      Identity id,
      Map<String, Object> fields,
      String source,
      Instant observed,
      String union,
      ChatRef memberOf,
      boolean active) {
    upsert(id, fields, source, observed, union, memberOf, active, false);
  }

  private void upsert(
      Identity id,
      Map<String, Object> fields,
      String source,
      Instant observed,
      String union,
      ChatRef memberOf,
      boolean active,
      boolean weak) {
    int identityIndex = lockIndex(id);
    int groupIndex =
        memberOf != null && memberOf.scene() == Scene.GROUP
            ? lockIndex(groupIdentity(memberOf))
            : identityIndex;
    // Take both locks in index order so membership updates can share the group lock with dissolution.
    var firstLock = identityLocks[Math.min(identityIndex, groupIndex)];
    var secondLock = identityLocks[Math.max(identityIndex, groupIndex)];
    firstLock.lock();
    if (secondLock != firstLock) secondLock.lock();
    try {
      upsertLocked(id, fields, source, observed, union, memberOf, active, weak);
    } finally {
      if (secondLock != firstLock) secondLock.unlock();
      firstLock.unlock();
    }
  }

  private void upsertLocked(
      Identity id,
      Map<String, Object> fields,
      String source,
      Instant observed,
      String union,
      ChatRef memberOf,
      boolean active,
      boolean weak) {
    var oldEntry = storedEntry(id);
    var old = oldEntry.map(CachedProfile::profile);
    if (memberOf != null && groupUnavailable(memberOf)) return;
    if (old.map(p -> LOST_SOURCE.equals(p.source())).orElse(false)) {
      boolean recovered = id.type() == EntityType.GROUP ? source.equals("GROUP_ADD_ROBOT")
          : source.equals("FRIEND_ADD") || source.equals("C2C_MESSAGE_CREATE");
      if (!recovered) return;
    }
    if (old.map(p -> DISSOLVED_SOURCE.equals(p.source())).orElse(false)) return;
    Map<String, Object> merged =
        new LinkedHashMap<>(old.map(Profile::fields).orElse(Map.of()));
    // Ordinary notices advance lastSeen independently of authoritative group info.
    boolean groupInfo = id.type() == EntityType.GROUP && fields.containsKey("group_info_updated_at");
    boolean staleInfo = groupInfo && merged.get("group_info_updated_at") instanceof Number previous
        && observed.toEpochMilli() < previous.longValue();
    if (groupInfo && !staleInfo) {
      merged.remove("owner_openid");
      merged.remove("owner_union_openid");
      merged.put("group_info_updated_at", observed.toEpochMilli());
    }
    if (memberOf != null) merged.remove("member_nickname");
    Set<String> relationshipFields =
        Set.of("nick", "member_nickname", "roles", "member_role", "joined_at");
    fields.forEach(
        (k, v) -> {
          if (groupInfo && (k.equals("group_info_updated_at")
              || (staleInfo && (k.equals("owner_openid") || k.equals("owner_union_openid"))))) return;
          if ((memberOf == null || !relationshipFields.contains(k))
              && v != null
              && (!(v instanceof String s) || !s.isBlank())
              && (old.isEmpty()
                  // User switch responses and notices are ordered by ApiObservations, not lastSeen.
                  || (id.type() == EntityType.USER && k.equals("allow_proactive_msg"))
                  || !observed.isBefore(old.get().lastSeen())
                  || !merged.containsKey(k))) merged.put(k, v);
        });
    long time = observed.toEpochMilli(),
        first = old.map(p -> Math.min(time, p.firstSeen().toEpochMilli())).orElse(time),
        last = old.map(p -> Math.max(time, p.lastSeen().toEpochMilli())).orElse(time);
    String display = displayNameOf(merged);
    boolean profileChanged =
        oldEntry.isEmpty()
            || !old.get().fields().equals(merged)
            || !oldEntry.get().displayName().equals(display)
            || !Objects.equals(old.get().source(), source)
            || first != old.get().firstSeen().toEpochMilli();
    boolean profileNeedsWrite =
        profileChanged
            || (last > oldEntry.get().persistedLastSeen()
                && last - oldEntry.get().persistedLastSeen() >= lastSeenWriteIntervalMillis);

    var policy = policies.get(id.bot());
    CachedUnion nextUnion =
        policy != null
                && policy.unionEnabled()
                && policy.unionScope() != null
                && !policy.unionScope().isBlank()
                && union != null
                && !union.isBlank()
            ? new CachedUnion(policy.unionScope(), id.type().name(), union)
            : null;
    boolean unionNeedsWrite = nextUnion != null && !nextUnion.equals(unionCache.get(id.key()));

    boolean trackMember = memberOf != null;
    String relation = trackMember ? Keys.join(memberOf.key(), id.key()) : null;
    CachedMember cachedMember = trackMember ? memberCache.get(relation) : null;
    boolean mayUpdateMember = trackMember && !(weak && cachedMember != null && !cachedMember.active());
    Map<String, Object> fastMembership = null;
    boolean memberNeedsWrite = false;
    if (mayUpdateMember) {
      if (cachedMember == null) {
        memberNeedsWrite = true;
      } else {
        fastMembership = new LinkedHashMap<>(cachedMember.fields());
        Map<String, Object> target = fastMembership;
        fields.forEach(
            (k, v) -> {
              if (relationshipFields.contains(k)
                  && v != null
                  && (!(v instanceof String s) || !s.isBlank())) target.put(k, v);
            });
        boolean memberChanged =
            cachedMember.active() != active
                || !cachedMember.fields().equals(fastMembership)
                || !Objects.equals(cachedMember.source(), source);
        if (time >= cachedMember.lastSeen())
          memberNeedsWrite =
              memberChanged
                  || (time > cachedMember.persistedLastSeen()
                      && time - cachedMember.persistedLastSeen() >= lastSeenWriteIntervalMillis);
      }
    }

    Profile updatedProfile =
        new Profile(
            id,
            Map.copyOf(merged),
            source,
            Instant.ofEpochMilli(first),
            Instant.ofEpochMilli(last),
            old.map(Profile::complete).orElse(false));

    if (!profileNeedsWrite && !unionNeedsWrite && !memberNeedsWrite) {
      profileCache.put(
          id.key(),
          new CachedProfile(updatedProfile, display, oldEntry.get().persistedLastSeen()));
      if (mayUpdateMember && cachedMember != null && time > cachedMember.lastSeen())
        memberCache.put(
            relation,
            new CachedMember(
                memberOf.key(),
                active,
                Map.copyOf(fastMembership),
                source,
                time,
                cachedMember.persistedLastSeen()));
      return;
    }

    final boolean writeMember = memberNeedsWrite;
    CachedMember[] persistedMember = new CachedMember[1];
    db.transaction.executeWithoutResult(
        tx -> {
          if (profileNeedsWrite) {
            if (old.isEmpty())
              db.jdbc.update(
                  "INSERT INTO"
                      + " astra_profiles(identity_key,bot_key,entity_type,identity_json,fields_json,display_name,source,first_seen,last_seen,complete_flag)"
                      + " VALUES(?,?,?,?,?,?,?,?,?,0)",
                  id.key(),
                  id.bot().key(),
                  id.type().name(),
                  JsonSupport.write(id),
                  JsonSupport.write(merged),
                  display,
                  source,
                  first,
                  last);
            else
              db.jdbc.update(
                  "UPDATE astra_profiles SET"
                      + " fields_json=?,display_name=?,source=?,first_seen=?,last_seen=? WHERE"
                      + " identity_key=? AND source<>?",
                  JsonSupport.write(merged),
                  display,
                  source,
                  first,
                  last,
                  id.key(),
                  DISSOLVED_SOURCE);
          }
          if (unionNeedsWrite) {
            int count =
                db.jdbc.update(
                    "UPDATE astra_union_links SET scope_name=?,entity_type=?,union_id=? WHERE"
                        + " identity_key=?",
                    nextUnion.scope(),
                    nextUnion.entityType(),
                    nextUnion.unionId(),
                    id.key());
            if (count == 0)
              db.jdbc.update(
                  "INSERT INTO astra_union_links(identity_key,scope_name,entity_type,union_id)"
                      + " VALUES(?,?,?,?)",
                  id.key(),
                  nextUnion.scope(),
                  nextUnion.entityType(),
                  nextUnion.unionId());
          }
          if (trackMember && writeMember) {
            CachedMember existing = cachedMember;
            if (existing == null) {
              existing =
                  db
                      .jdbc
                      .query(
                          "SELECT fields_json,active_flag,source,last_seen FROM astra_members WHERE"
                              + " relation_key=?",
                          (r, n) ->
                              new CachedMember(
                                  memberOf.key(),
                                  r.getInt(2) != 0,
                                  JsonSupport.map(r.getString(1)),
                                  r.getString(3),
                                  r.getLong(4),
                                  r.getLong(4)),
                          relation)
                      .stream()
                      .findFirst()
                      .orElse(null);
            }
            if (existing != null && (time < existing.lastSeen() || weak && !existing.active())) {
              persistedMember[0] = existing;
              return;
            }
            var membership = new LinkedHashMap<>(existing == null ? Map.of() : existing.fields());
            fields.forEach(
                (k, v) -> {
                  if (relationshipFields.contains(k)
                      && v != null
                      && (!(v instanceof String s) || !s.isBlank())) membership.put(k, v);
                });
            String membershipJson = JsonSupport.write(membership);
            if (existing == null) {
              db.jdbc.update(
                  "INSERT INTO"
                      + " astra_members(relation_key,chat_key,member_key,active_flag,last_seen,fields_json,source,chat_json,member_json)"
                      + " VALUES(?,?,?,?,?,?,?,?,?)",
                  relation,
                  memberOf.key(),
                  id.key(),
                  active ? 1 : 0,
                  time,
                  membershipJson,
                  source,
                  JsonSupport.write(memberOf),
                  JsonSupport.write(id));
            } else {
              db.jdbc.update(
                  "UPDATE astra_members SET active_flag=?,last_seen=?,fields_json=?,source=?"
                      + " WHERE relation_key=? AND last_seen<=?",
                  active ? 1 : 0,
                  time,
                  membershipJson,
                  source,
                  relation,
                  time);
            }
            persistedMember[0] =
                new CachedMember(
                    memberOf.key(), active, Map.copyOf(membership), source, time, time);
          }
        });

    long persistedProfileLastSeen =
        profileNeedsWrite ? last : oldEntry.get().persistedLastSeen();
    profileCache.put(
        id.key(), new CachedProfile(updatedProfile, display, persistedProfileLastSeen));
    if (unionNeedsWrite) unionCache.put(id.key(), nextUnion);
    if (persistedMember[0] != null) memberCache.put(relation, persistedMember[0]);
  }

  public void observe(Event e) {
    String type = e.data().platformType();
    var chat = e.chat();
    Identity recovered = null;
    if (chat.scene() == Scene.GROUP && (type.equals("GROUP_ADD_ROBOT") || type.equals("GROUP_DEL_ROBOT")))
      recovered = groupIdentity(chat);
    else if (chat.scene() == Scene.C2C && (type.equals("FRIEND_ADD") || type.equals("C2C_MESSAGE_CREATE")))
      recovered = new Identity(e.bot(), EntityType.USER, "user_openid", chat.id());
    if (recovered == null) {
      observeFields(e);
      return;
    }
    synchronized (this) {
      relationRequests.remove(recovered);
      observeFields(e);
    }
  }

  @SuppressWarnings("unchecked")
  private void observeFields(Event e) {
    Map<String, Object> raw = e.data().raw();
    String type = e.data().platformType();
    Instant time = e.data().occurredAt();
    var chat = e.chat();
    if (type.equals("GROUP_MEMBER_ROLE_CHANGE")
        && (chat.scene() != Scene.GROUP
            || !(raw.get("group_openid") instanceof String group)
            || group.isBlank()
            || !group.equals(chat.id()))) return;
    if (chat.scene() == Scene.GROUP) {
      Map<String, Object> fields = new LinkedHashMap<>();
      if (raw.containsKey("group_name")) {
        fields.put("name", raw.get("group_name"));
        fields.put("group_name", raw.get("group_name"));
      }
      if (e instanceof MessageEvent || type.equals("GROUP_ADD_ROBOT"))
        fields.put("bot_present", true);
      if (type.equals("GROUP_DEL_ROBOT")) fields.put("bot_present", false);
      upsert(
          new Identity(e.bot(), EntityType.GROUP, "group_openid", chat.id()),
          fields,
          type,
          time,
          text(raw.get("union_group_openid")),
          null,
          true);
    }
    if (!chat.guildId().isBlank()
        && (chat.scene() == Scene.CHANNEL || chat.scene() == Scene.CHANNEL_DM))
      upsert(
          new Identity(e.bot(), EntityType.GUILD, "guild_id", chat.guildId()),
          Map.of(),
          type,
          time,
          null,
          null,
          true);
    if (chat.scene() == Scene.CHANNEL)
      upsert(
          new Identity(e.bot(), EntityType.CHANNEL, "channel_id", chat.id()),
          Map.of("guild_id", chat.guildId()),
          type,
          time,
          null,
          null,
          true);
    boolean memberNotice = e instanceof NoticeEvent notice && notice.memberChange() != null;
    if (e.actor() != null && !memberNotice) {
      Map<String, Object> author =
          raw.get("author") instanceof Map<?, ?> m
              ? (Map<String, Object>) m
              : raw.get("user") instanceof Map<?, ?> m
                  ? (Map<String, Object>) m
                  : new LinkedHashMap<>();
      Map<String, Object> fields = new LinkedHashMap<>(author);
      if (type.startsWith("GUILD_MEMBER"))
        for (String field : List.of("nick", "roles", "joined_at"))
          if (raw.containsKey(field)) fields.put(field, raw.get(field));
      if (raw.get("member") instanceof Map<?, ?> member) {
        if (member.get("nick") != null) fields.put("nick", member.get("nick"));
        if (member.get("roles") != null) fields.put("roles", member.get("roles"));
      }
      if (raw.get("member_role") != null) fields.put("member_role", raw.get("member_role"));
      ChatRef relation =
          type.startsWith("GUILD_MEMBER") && !chat.guildId().isBlank()
              ? new ChatRef(e.bot(), Scene.SYSTEM, chat.guildId(), chat.guildId())
              : !(e instanceof RequestEvent)
                      && (chat.scene() == Scene.GROUP || chat.scene() == Scene.CHANNEL)
                  ? chat
                  : null;
      upsert(
          e.actor(),
          fields,
          type,
          time,
          text(author.get("union_openid")),
          relation,
          !type.endsWith("MEMBER_REMOVE"),
          !(e instanceof MessageEvent));
    }
    if (e instanceof MessageEvent message && message.message().content() != null) {
      for (var mentioned : message.message().content().mentions())
        observeMember(
            mentioned,
            type,
            time,
            chat.scene() == Scene.GROUP || chat.scene() == Scene.CHANNEL ? chat : null,
            true,
            true);
    }
    if (e instanceof RequestEvent request && request.request() != null) {
      observeMember(request.request().applicant(), type, time, null, true, true);
      observeMember(request.request().inviter(), type, time, chat, true, true);
      observeMember(request.request().operator(), type, time, chat, true, true);
    }
    if (e instanceof NoticeEvent notice && notice.memberChange() != null) {
      var change = notice.memberChange();
      var relation =
          chat.scene() == Scene.GROUP
              ? chat
              : new ChatRef(e.bot(), Scene.SYSTEM, chat.guildId(), chat.guildId());
      observeMember(
          change.target(), type, time, relation, change.kind() != MemberChange.Kind.LEFT,
          type.equals("GROUP_MEMBER_ROLE_CHANGE"));
      observeMember(change.inviter(), type, time, relation, true, true);
      if (change.target() == null
          || change.operator() == null
          || !Objects.equals(change.target().identity(), change.operator().identity()))
        observeMember(change.operator(), type, time, relation, true, true);
    }
    if (type.startsWith("GUILD_") && !type.startsWith("GUILD_MEMBER")) {
      String id = text(raw.get("id"));
      if (!id.isBlank())
        upsert(
            new Identity(e.bot(), EntityType.GUILD, "guild_id", id),
            raw,
            type,
            time,
            null,
            null,
            !type.equals("GUILD_DELETE"));
    }
    if (type.startsWith("CHANNEL_")) {
      String id = text(raw.get("id"));
      if (!id.isBlank())
        upsert(
            new Identity(e.bot(), EntityType.CHANNEL, "channel_id", id),
            raw,
            type,
            time,
            null,
            null,
            !type.equals("CHANNEL_DELETE"));
    }
  }

  public static String text(Object o) {
    return o == null ? "" : o.toString();
  }

  private void observeMember(
      PlatformMember member,
      String source,
      Instant time,
      ChatRef chat,
      boolean present,
      boolean weak) {
    if (member == null || member.identity() == null) return;
    var fields = new LinkedHashMap<String, Object>();
    if (member.username() != null) fields.put("username", member.username());
    if (member.avatar() != null) fields.put("avatar", member.avatar());
    if (member.bot() != null) fields.put("bot", member.bot());
    if (member.memberRole() != null && !member.memberRole().isBlank())
      fields.put("member_role", member.memberRole());
    if (member.memberNickname() != null) fields.put("member_nickname", member.memberNickname());
    if (member.nick() != null) fields.put("nick", member.nick());
    if (!member.roles().isEmpty()) fields.put("roles", member.roles());
    if (member.joinedAt() != null) fields.put("joined_at", member.joinedAt().toString());
    upsert(member.identity(), fields, source, time, member.unionOpenid(), chat, present, weak);
  }

  public static void validatePage(int offset, int limit) {
    if (offset < 0 || limit < 1 || limit > 500)
      throw new IllegalArgumentException("offset >= 0 and limit 1..500 required");
  }

  private static <T> Page<T> page(List<T> rows, int offset, int limit) {
    return new Page<>(rows.stream().limit(limit).toList(), offset, limit, rows.size() > limit);
  }
}
