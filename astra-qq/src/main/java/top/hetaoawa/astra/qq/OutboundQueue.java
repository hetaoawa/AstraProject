package top.hetaoawa.astra.qq;

import com.fasterxml.jackson.annotation.JsonAlias;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;

/** Ordered lanes per chat/operation; waiting quotas never occupy a bot's HTTP permits. */
public final class OutboundQueue implements AutoCloseable {
  public record Job(
      String id,
      BotId bot,
      String owner,
      String method,
      String path,
      Map<String, Object> query,
      Map<String, Object> body,
      String uploadUrl,
      String bytes,
      Map<String, String> headers,
      Map<String, UploadFile> files,
      long expiresAt,
      boolean replyReserved,
      @JsonAlias("groupReplySource") ChatRef replySource,
      @JsonAlias("automaticGroupReply") boolean automaticReply) {
    public Job(
        String id,
        BotId bot,
        String owner,
        String method,
        String path,
        Map<String, Object> query,
        Map<String, Object> body,
        String uploadUrl,
        String bytes,
        Map<String, String> headers,
        Map<String, UploadFile> files,
        long expiresAt) {
      this(
          id, bot, owner, method, path, query, body, uploadUrl, bytes, headers, files, expiresAt,
          false, null, false);
    }
  }

  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OutboundQueue.class);
  private static final int MAX_REPLY_CANDIDATES = 3;
  private final EventQueue queue;
  private final OutboundStore store;
  private final Map<BotId, DirectQqApi> apis;
  private final Map<BotId, String> replyAdmins;
  private final BiPredicate<Identity, String> matchesUnion;

  private record Work(EventQueue.Delivery delivery, Job job) {}

  private final ConcurrentMap<String, ConcurrentLinkedQueue<Work>> lanes =
      new ConcurrentHashMap<>();
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final AtomicBoolean running = new AtomicBoolean(true);
  private static final int MAX_JOB_BYTES = 16 * 1024 * 1024;
  private final ConcurrentMap<String, Submission> pending = new ConcurrentHashMap<>();

  static final class PluginCancelled extends CancellationException {
    final boolean beforeTransmission;

    PluginCancelled(boolean beforeTransmission) {
      super("Plugin disabled");
      this.beforeTransmission = beforeTransmission;
    }
  }

  static final class Submission {
    final Job job;
    final Runnable active;
    final CompletableFuture<ApiResponse> result = new CompletableFuture<>();
    private boolean cancelled;
    private boolean targetStarted;
    private volatile boolean consuming;
    private CompletableFuture<HttpResponse<String>> exchange;

    Submission(Job job, Runnable active) {
      this.job = job;
      this.active = active;
    }

    synchronized void checkActive() {
      if (cancelled || result.isCancelled()) throw new PluginCancelled(!targetStarted);
      try {
        active.run();
      } catch (IllegalStateException disabled) {
        throw new PluginCancelled(!targetStarted);
      }
    }

    synchronized CompletableFuture<HttpResponse<String>> send(
        Supplier<CompletableFuture<HttpResponse<String>>> transport, boolean targetRequest) {
      checkActive();
      exchange = transport.get();
      targetStarted |= targetRequest;
      return exchange;
    }

    void cancel() {
      CompletableFuture<HttpResponse<String>> sending;
      boolean beforeTransmission;
      synchronized (this) {
        cancelled = true;
        sending = exchange;
        beforeTransmission = !targetStarted;
      }
      if (sending != null) sending.cancel(true);
      result.completeExceptionally(new PluginCancelled(beforeTransmission));
    }
  }

  private static final int OBSERVED_DEDUP_CAPACITY = 8192;
  private final Map<String, Boolean> observedEvents =
      Collections.synchronizedMap(
          new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
              return size() > OBSERVED_DEDUP_CAPACITY;
            }
          });

  public interface Observer {
    default void check(Job job) {}

    default void checkRelation(ChatRef target) {}

    default void before(Job job) {}

    default void starting(Job job) {}

    void after(Job job, ApiResponse response, Throwable failure);

    default void after(Job job, ApiResponse response, Throwable failure, OutboundLimits.SwitchRead setting) {
      after(job, response, failure);
    }

    default void discard(Job job) {}
  }

  private final Observer observer;

  public OutboundQueue(
      EventQueue queue,
      OutboundStore store,
      Map<BotId, DirectQqApi> apis,
      Map<BotId, Double> rates,
      BiConsumer<Job, ApiResponse> observer) {
    this(
        queue,
        store,
        apis,
        rates,
        new Observer() {
          public void after(Job job, ApiResponse response, Throwable error) {
            if (error == null) observer.accept(job, response);
          }
        });
  }

  public OutboundQueue(
      EventQueue queue,
      OutboundStore store,
      Map<BotId, DirectQqApi> apis,
      Map<BotId, Double> rates,
      Observer observer) {
    this(queue, store, apis, observer, Map.of(), (user, union) -> false);
  }

  public OutboundQueue(
      EventQueue queue,
      OutboundStore store,
      Map<BotId, DirectQqApi> apis,
      Observer observer,
      Map<BotId, String> replyAdmins,
      BiPredicate<Identity, String> matchesUnion) {
    this.queue = queue;
    this.store = store;
    this.apis = Map.copyOf(apis);
    this.observer = observer;
    this.replyAdmins = Map.copyOf(replyAdmins);
    this.matchesUnion = matchesUnion;
    store.recover(queue.backend().equals("redis"));
    apis.keySet().forEach(bot -> workers.submit(() -> consume(bot)));
  }

  public OutboundQueue(
      EventQueue queue, OutboundStore store, Map<BotId, DirectQqApi> apis, Observer observer) {
    this(queue, store, apis, Map.of(), observer);
  }

  public PlatformApi owned(String owner, BotId bot) {
    return owned(owner, bot, () -> {});
  }

  public PlatformApi owned(String owner, BotId bot, Runnable active) {
    var direct = apis.get(bot);
    return new QqPlatformWorkflows(bot, direct.acknowledged, active) {
      public Map<String, ApiOperation> operations() {
        return direct.operations();
      }

      public CompletionStage<ApiResponse> call(
          String operation,
          Map<String, String> path,
          Map<String, Object> query,
          Map<String, Object> body) {
        try {
          var op = direct.operations().get(operation);
          if (op == null) throw new IllegalArgumentException("Unknown operation: " + operation);
          return raw(op.method(), RouteCatalog.expand(op.pathTemplate(), path), query, body);
        } catch (Throwable e) {
          return CompletableFuture.failedFuture(e);
        }
      }

      public CompletionStage<ApiResponse> raw(
          String method, String path, Map<String, Object> query, Map<String, Object> body) {
        try {
          checkActive();
          MessageChecks.validate(method, path, body);
          String mid = body.get("msg_id") instanceof String id ? id : "";
          var chat = mid.isBlank() ? null : passiveMessageTarget(bot, method, path);
          if (chat != null) {
            if (body.containsKey("event_id")
                || Boolean.parseBoolean(String.valueOf(body.get("is_wakeup"))))
              throw new IllegalArgumentException(
                  "msg_id cannot be combined with event_id or is_wakeup");
            Integer expectedSequence =
                body.get("msg_seq") == null
                    ? null
                    : Integer.valueOf(QqJson.string(body.get("msg_seq")));
            return submitReply(
                owner,
                chat,
                path,
                query,
                body,
                claim(chat, mid, expectedSequence),
                chat.scene() == Scene.GROUP ? chat : null,
                active);
          }
          return submit(owner, bot, method, path, query, body, null, null, Map.of(), 0, active);
        } catch (RuntimeException failure) {
          return CompletableFuture.failedFuture(failure);
        }
      }

      public CompletionStage<ApiResponse> uploadPart(
          String url, byte[] bytes, Map<String, String> headers) {
        return submitPart(url, bytes, headers, 0);
      }

      @Override
      public CompletionStage<ApiResponse> uploadPart(
          String url, byte[] bytes, Map<String, String> headers, Instant deadline) {
        if (!Instant.now().isBefore(deadline))
          return CompletableFuture.failedFuture(QqMediaUploads.expired());
        return submitPart(url, bytes, headers, deadline.toEpochMilli());
      }

      private CompletionStage<ApiResponse> submitPart(
          String url, byte[] bytes, Map<String, String> headers, long deadline) {
        checkActive();
        return submit(
            owner,
            bot,
            "PUT",
            "",
            Map.of(),
            Map.of(),
            url,
            Base64.getEncoder().encodeToString(bytes),
            headers,
            deadline,
            active);
      }

      @Override
      void checkUploadPartSize(String url, int size, Map<String, String> headers) {
        var envelope =
            new Job(
                "0".repeat(36),
                bot,
                owner,
                "PUT",
                "",
                Map.of(),
                Map.of(),
                url,
                "",
                headers,
                Map.of(),
                0);
        checkPayloadSize(QqJson.write(envelope), 4L * ((size + 2L) / 3));
      }

      public CompletionStage<ApiResponse> multipart(
          String method, String path, Map<String, String> fields, Map<String, UploadFile> files) {
        checkActive();
        // submitFiles treats requests without files as JSON.
        if (files.isEmpty()) {
          try {
            MessageChecks.multipart(path, fields, files);
          } catch (IllegalArgumentException failure) {
            return CompletableFuture.failedFuture(failure);
          }
        }
        return submitFiles(
            owner,
            bot,
            method,
            path,
            Map.of(),
            new LinkedHashMap<>(fields),
            null,
            null,
            Map.of(),
            files,
            0,
            false,
            null,
            false,
            active);
      }
    };
  }

  CompletionStage<ApiResponse> submitNoticeReply(
      String owner,
      ChatRef chat,
      String path,
      Map<String, Object> body,
      long deadline,
      Runnable active) {
    if (System.currentTimeMillis() >= deadline)
      return CompletableFuture.failedFuture(noticeExpired());
    return submit(
        owner, chat.bot(), "POST", path, Map.of(), body, null, null, Map.of(), deadline, active);
  }

  private static PlatformException noticeExpired() {
    return new PlatformException(
        "Passive notice reply expired", 0, "NOTICE_REPLY_EXPIRED", "", true, null);
  }

  /** Collect before dispatch so messages without a matching plugin handler remain usable. */
  public void observe(Event event) {
    if (!(event instanceof MessageEvent message)) return;
    if (!apis.containsKey(message.data().bot())) return;
    var scene = message.chat().scene();
    if (scene != Scene.GROUP && scene != Scene.C2C) return;
    long occurredAt = message.data().occurredAt().toEpochMilli();
    long deadline = replyDeadline(message);
    if (scene == Scene.C2C) {
      String dedupKey = "C2C|" + message.key() + "|" + deadline;
      if (observedEvents.containsKey(dedupKey)) return;
      store.rememberReply(message.chat().key(), message.message().id(), deadline, 4);
      observedEvents.put(dedupKey, Boolean.TRUE);
      return;
    }
    String type = message.data().platformType();
    if (!type.equals("GROUP_MESSAGE_CREATE") && !type.equals("GROUP_AT_MESSAGE_CREATE")) return;
    String admin = replyAdmins.get(message.bot());
    var content = message.message().content();
    var author = content == null ? null : content.author();
    Boolean adminHasRole = adminRole(admin, author);
    if (adminHasRole == null && admin != null && !admin.isBlank() && content != null)
      for (var mention : content.mentions()) {
        adminHasRole = adminRole(admin, mention);
        if (adminHasRole != null) break;
      }
    var sender =
        author == null
            ? null
            : new OutboundStore.GroupSender(
                nonblank(author.userOpenid()), nonblank(author.unionOpenid()));
    String dedupKey =
        "GROUP|"
            + message.key()
            + "|"
            + type
            + "|"
            + occurredAt
            + "|"
            + deadline
            + "|"
            + adminHasRole
            + "|"
            + (sender == null ? "" : sender.userOpenid() + ":" + sender.unionOpenid());
    if (observedEvents.containsKey(dedupKey)) return;
    store.observeGroupReply(
        message.chat().key(),
        message.message().id(),
        occurredAt,
        deadline,
        type.equals("GROUP_MESSAGE_CREATE"),
        admin,
        adminHasRole,
        sender);
    observedEvents.put(dedupKey, Boolean.TRUE);
  }

  static long replyDeadline(MessageEvent message) {
    var scene = message.chat().scene();
    return message
        .data()
        .occurredAt()
        .plusSeconds(scene == Scene.GROUP || scene == Scene.C2C ? 3600 : 300)
        .toEpochMilli();
  }

  private static String nonblank(String field) {
    return field == null || field.isBlank() ? null : field;
  }

  private static Boolean adminRole(String admin, PlatformMember member) {
    if (admin == null
        || admin.isBlank()
        || member == null
        || !(admin.equals(member.memberOpenid()) || admin.equals(member.userOpenid()))) return null;
    return switch (Objects.toString(member.memberRole(), "")) {
      case "owner", "admin" -> true;
      case "member" -> false;
      default -> null;
    };
  }

  private static ChatRef passiveMessageTarget(BotId bot, String method, String path) {
    if (!"POST".equals(method)) return null;
    String[] parts = path.split("/", -1);
    if (parts.length != 5
        || !parts[0].isEmpty()
        || !"v2".equals(parts[1])
        || !"messages".equals(parts[4])
        || parts[3].isBlank()) return null;
    Scene scene =
        switch (parts[2]) {
          case "groups" -> Scene.GROUP;
          case "users" -> Scene.C2C;
          default -> null;
        };
    return scene == null
        ? null
        : new ChatRef(
            bot,
            scene,
            URLDecoder.decode(parts[3].replace("+", "%2B"), StandardCharsets.UTF_8),
            "");
  }

  private OutboundStore.GroupReply groupReply(ChatRef source, boolean automatic) {
    return new OutboundStore.GroupReply(source.key(), replyAdmins.get(source.bot()), automatic);
  }

  OutboundStore.Reply claim(ChatRef source, String messageId) {
    return claim(source, messageId, null);
  }

  private OutboundStore.Reply claim(ChatRef source, String messageId, Integer expectedSequence) {
    observer.checkRelation(source);
    long now = System.currentTimeMillis();
    return source.scene() == Scene.GROUP
        ? store.claimGroupReply(groupReply(source, false), messageId, now, expectedSequence)
        : store.claimReply(source.key(), messageId, now, expectedSequence);
  }

  private OutboundStore.Reply claimLatestReply(ChatRef source, Set<String> excluded) {
    observer.checkRelation(source);
    long now = System.currentTimeMillis();
    return source.scene() == Scene.GROUP
        ? store.claimGroupReply(groupReply(source, true), null, now, null, excluded)
        : store.claimReply(source.key(), null, now, null, excluded);
  }

  void checkRelation(ChatRef target) {
    observer.checkRelation(target);
  }

  boolean isGroupSender(ChatRef source, String messageId, String userOpenid) {
    var sender = store.groupSender(source.key(), messageId, System.currentTimeMillis());
    if (sender == null) return false;
    if (sender.userOpenid() != null) return sender.userOpenid().equals(userOpenid);
    return sender.unionOpenid() != null
        && matchesUnion.test(
            new Identity(source.bot(), EntityType.USER, "user_openid", userOpenid),
            sender.unionOpenid());
  }

  CompletionStage<ApiResponse> submitReply(
      String owner,
      ChatRef target,
      String path,
      Map<String, Object> query,
      Map<String, Object> body,
      OutboundStore.Reply reply,
      ChatRef groupSource,
      Runnable active) {
    if (reply == null)
      return CompletableFuture.failedFuture(
          new PlatformException(
              "Passive reply is unavailable for this target",
              0,
              "REPLY_UNAVAILABLE",
              "",
              true,
              null));
    return submitFiles(
        owner,
        target.bot(),
        "POST",
        path,
        query,
        messageBody(body, reply),
        null,
        null,
        Map.of(),
        Map.of(),
        reply.expiresAt(),
        true,
        groupSource,
        false,
        active);
  }

  CompletionStage<ApiResponse> submitAutomaticMessage(
      String owner, ChatRef target, String path, Map<String, Object> body, Runnable active) {
    MessageChecks.validate("POST", path, body);
    var reply = claimLatestReply(target, Set.of());
    return submitFiles(
        owner,
        target.bot(),
        "POST",
        path,
        Map.of(),
        messageBody(body, reply),
        null,
        null,
        Map.of(),
        Map.of(),
        reply == null ? 0 : reply.expiresAt(),
        reply != null,
        target,
        true,
        active);
  }

  private static Map<String, Object> messageBody(
      Map<String, Object> body, OutboundStore.Reply reply) {
    var request = new LinkedHashMap<>(body);
    if (reply == null) {
      request.remove("msg_id");
      request.remove("msg_seq");
    } else {
      request.put("msg_id", reply.messageId());
      request.put("msg_seq", reply.sequence());
      request.remove("event_id");
      request.remove("is_wakeup");
    }
    return Collections.unmodifiableMap(request);
  }

  public CompletionStage<ApiResponse> submit(
      String owner,
      BotId bot,
      String method,
      String path,
      Map<String, Object> query,
      Map<String, Object> body,
      String upload,
      String bytes,
      Map<String, String> headers,
      long expiresAt) {
    return submit(
        owner, bot, method, path, query, body, upload, bytes, headers, expiresAt, () -> {});
  }

  CompletionStage<ApiResponse> submit(
      String owner,
      BotId bot,
      String method,
      String path,
      Map<String, Object> query,
      Map<String, Object> body,
      String upload,
      String bytes,
      Map<String, String> headers,
      long expiresAt,
      Runnable active) {
    return submitFiles(
        owner, bot, method, path, query, body, upload, bytes, headers, Map.of(), expiresAt, false,
        null, false, active);
  }

  private static void checkPayloadSize(String payload, long extraBytes) {
    if (payload.getBytes(StandardCharsets.UTF_8).length + extraBytes > MAX_JOB_BYTES)
      throw new IllegalArgumentException(
          "Outbound request exceeds 16 MiB; upload media in smaller parts");
  }

  private CompletionStage<ApiResponse> submitFiles(
      String owner,
      BotId bot,
      String method,
      String path,
      Map<String, Object> query,
      Map<String, Object> body,
      String upload,
      String bytes,
      Map<String, String> headers,
      Map<String, UploadFile> files,
      long expiresAt,
      boolean replyReserved,
      ChatRef replySource,
      boolean automaticReply,
      Runnable active) {
    String id = UUID.randomUUID().toString();
    Submission submission = null;
    try {
      if (!files.isEmpty()) MessageChecks.multipart(path, body, files);
      MessageChecks.validate(method, path, body);
      var job =
          new Job(
              id,
              bot,
              owner,
              method,
              path,
              Collections.unmodifiableMap(new LinkedHashMap<>(query)),
              Collections.unmodifiableMap(new LinkedHashMap<>(body)),
              upload,
              bytes,
              Map.copyOf(headers),
              Map.copyOf(files),
              expiresAt,
              replyReserved,
              replySource,
              automaticReply);
      checkTarget(job);
      String payload = QqJson.write(job);
      checkPayloadSize(payload, 0);
      submission = new Submission(job, active);
      submission.checkActive();
      store.reserve(id, bot.key(), owner);
      pending.put(id, submission);
      observer.before(job);
      submission.checkActive();
      if (!running.get()) throw queueUnavailable(true);
      if (!offer(bot, payload)) throw queueUnavailable(!queue.backend().equals("redis"));
      return submission.result;
    } catch (Throwable error) {
      if (submission == null) return CompletableFuture.failedFuture(error);
      if (pending.get(id) != submission) return submission.result.isDone()
          ? submission.result : CompletableFuture.failedFuture(error);
      try {
        if (settle(submission.job, "REJECTED", error.toString(), 0, error))
          notifyAfter(submission.job, null, error, null);
        else if (submission.consuming)
          return submission.result; // The consumer took ownership despite a lost offer response.
      } catch (RuntimeException bookkeeping) {
        bookkeeping.addSuppressed(error);
        error = bookkeeping;
      }
      pending.remove(id, submission);
      submission.result.completeExceptionally(error);
      return submission.result;
    }
  }

  private static PlatformException queueUnavailable(boolean outcomeKnown) {
    return new PlatformException(
        "Outbound queue full or unavailable", 0, "QUEUE_UNAVAILABLE", "", outcomeKnown, null);
  }

  private boolean offer(BotId bot, String payload) {
    try {
      return queue.offer(bot, payload);
    } catch (RuntimeException failure) {
      throw new PlatformException(
          "Outbound queue submission outcome unknown", 0, "QUEUE_UNAVAILABLE", "", false, failure);
    }
  }

  private void consume(BotId bot) {
    while (running.get()) {
      try {
        var delivery = queue.poll(bot, Duration.ofSeconds(1));
        if (delivery == null) continue;
        Job job = QqJson.MAPPER.readValue(delivery.payload(), Job.class);
        var limits = apis.get(bot).limits();
        String key =
            limits == null
                ? Keys.join(bot.key(), job.method(), job.path())
                : limits.lane(job.method(), job.path(), job.body(), job.uploadUrl() != null);
        lanes.compute(
            key,
            (k, lane) -> {
              boolean create = lane == null;
              if (create) lane = new ConcurrentLinkedQueue<>();
              lane.add(new Work(delivery, job));
              if (create) workers.submit(() -> drainLane(k));
              return lane;
            });
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Throwable e) {
        org.slf4j.LoggerFactory.getLogger(OutboundQueue.class)
            .warn("Outbound backend unavailable; waiting for recovery");
        try {
          Thread.sleep(1000);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  private void drainLane(String key) {
    while (running.get()) {
      AtomicReference<Work> current = new AtomicReference<>();
      lanes.computeIfPresent(
          key,
          (k, lane) -> {
            current.set(lane.poll());
            return current.get() == null ? null : lane;
          });
      Work work = current.get();
      if (work == null) return;
      try {
        execute(work);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private void execute(Work work) throws InterruptedException {
    var setting = new AtomicReference<OutboundLimits.SwitchRead>();
    try {
      execute(work, setting);
    } finally {
      if (setting.get() != null) setting.get().close();
    }
  }

  private void execute(Work work, AtomicReference<OutboundLimits.SwitchRead> setting)
      throws InterruptedException {
    Job job = work.job();
    ApiResponse response = null;
    Throwable error = null;
    var generation = new AtomicLong();
    var started = new AtomicBoolean();
    boolean continuing = false;
    var submission = pending.get(job.id());
    if (submission != null) submission.consuming = true;
    if (submission == null) {
      try {
        if (store.settled(job.id())) {
          acknowledge(work);
          return;
        }
      } catch (RuntimeException failure) {
        LOG.error("Cannot verify redelivered outbound job {}", job.id(), failure);
        return;
      }
    }
    try {
      while (running.get() && !queue.healthy()) {
        checkPending(submission);
        Thread.sleep(250);
      }
      var rejected = new HashSet<String>();
      if (job.automaticReply() && !job.replyReserved())
        job = selectReply(job, rejected, submission);
      while (true) {
        var refused = new AtomicBoolean();
        try {
          response = transmit(job, generation, submission, started, setting, refused, continuing);
          break;
        } catch (PlatformException failure) {
          if (job.expiresAt() > 0 && job.body().containsKey("event_id")) {
            String message =
                switch (failure.code()) {
                  case "40034025" -> "QQ rejected the passive notice event ID as invalid";
                  case "40034026" -> "QQ rejected the passive notice event ID as expired";
                  default -> null;
                };
            if (message != null)
              throw new PlatformException(
                  message,
                  failure.status(),
                  failure.code(),
                  failure.traceId(),
                  failure.outcomeKnown(),
                  failure,
                  failure.headers());
          }
          if (!job.automaticReply() || !job.replyReserved()) throw failure;
          if (started.get() && refused.get()) {
            String mid = (String) job.body().get("msg_id");
            if (!store.retryRejectedReply(job.id(), job.replySource().key(), mid, groupReply(job),
                generation.get(), "40034128".equals(failure.code()), System.currentTimeMillis(),
                job.expiresAt())) throw notReplayed();
            generation.set(0);
            continuing = true;
            started.set(false);
            var previous = setting.getAndSet(null);
            if (previous != null) previous.close();
          } else if (started.get() || failure.status() != 0
              || !("REPLY_EXPIRED".equals(failure.code())
                  || "REPLY_UNAVAILABLE".equals(failure.code()))) throw failure;
          checkPending(submission);
          if (!rejected.add((String) job.body().get("msg_id"))
              || rejected.size() >= MAX_REPLY_CANDIDATES) throw failure;
          job = selectReply(job, rejected, submission);
        }
      }
    } catch (Throwable e) {
      error = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
    }
    if (!running.get()) return;
    String state = error == null ? "SUCCESS"
        : error instanceof CancellationException ? "CANCELLED" : "FAILED";
    String result = error == null ? QqJson.write(response) : error.toString();
    boolean owner;
    try {
      owner = settle(job, state, result, generation.get(), error);
    } catch (RuntimeException failure) {
      // Leave delivery unacknowledged. STARTED prevents another HTTP attempt after recovery.
      if (submission != null) {
        pending.remove(job.id(), submission);
        submission.result.completeExceptionally(failure);
      }
      LOG.error("Outbound settlement failed for {}", job.id(), failure);
      try {
        observer.discard(job);
      } catch (RuntimeException cleanup) {
        LOG.warn("Outbound tracking cleanup failed for {}", job.id(), cleanup);
      }
      return;
    }
    if (owner) notifyAfter(job, response, error, setting.get());
    acknowledge(work);
    if (submission != null) {
      if (owner) {
        if (error == null) submission.result.complete(response);
        else submission.result.completeExceptionally(error);
      } else if (!submission.result.isDone()) submission.result.completeExceptionally(notReplayed());
      pending.remove(job.id(), submission);
    }
  }

  private boolean settle(Job job, String state, String result, long generation, Throwable error) {
    long outcomeAt = System.currentTimeMillis();
    var group = groupReply(job);
    boolean uncertain = false;
    for (int attempt = 1; ; attempt++) {
      try {
        // A failed acknowledgement and a failed verification may hide a committed transition.
        if (uncertain && store.finished(job.id(), state, result)) return true;
        boolean won;
        if (group != null && generation > 0
            && (error == null || error instanceof PlatformException failure && failure.status() > 0))
          won = store.tryFinishGroupReply(job.id(), state, result, group, generation,
              error instanceof PlatformException failure && "40034128".equals(failure.code()),
              outcomeAt, job.expiresAt());
        else won = store.tryFinish(job.id(), state, result);
        return won || uncertain && store.finished(job.id(), state, result);
      } catch (RuntimeException failure) {
        uncertain = true;
        try {
          if (store.finished(job.id(), state, result)) return true;
        } catch (RuntimeException verification) {
          if (failure != verification) failure.addSuppressed(verification);
        }
        if (attempt == 3 || !running.get() || Thread.currentThread().isInterrupted())
          throw new PlatformException("Cannot confirm outbound settlement", 0,
              "SETTLEMENT_FAILED", "", false, failure);
        try {
          Thread.sleep(50L * attempt);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new PlatformException("Interrupted during outbound settlement", 0,
              "SETTLEMENT_FAILED", "", false, interrupted);
        }
      }
    }
  }

  private void notifyAfter(Job job, ApiResponse response, Throwable error,
      OutboundLimits.SwitchRead setting) {
    try {
      observer.after(job, response, error, setting);
    } catch (Throwable failure) {
      LOG.error("Outbound observer failed for settled job {}", job.id(), failure);
    }
  }

  private void acknowledge(Work work) {
    try {
      queue.acknowledge(work.delivery());
    } catch (RuntimeException failure) {
      LOG.warn("Deferring acknowledgement of outbound job {}", work.job().id(), failure);
      workers.submit(() -> retryAcknowledge(work.delivery()));
    }
  }

  private void retryAcknowledge(EventQueue.Delivery delivery) {
    while (running.get()) {
      try {
        Thread.sleep(1000);
        queue.acknowledge(delivery);
        return;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException failure) {
        LOG.warn("Outbound acknowledgement still pending for {}", delivery.id(), failure);
      }
    }
  }

  private Job selectReply(Job job, Set<String> rejected, Submission submission) {
    checkPending(submission);
    var reply = claimLatestReply(job.replySource(), rejected);
    return new Job(
        job.id(),
        job.bot(),
        job.owner(),
        job.method(),
        job.path(),
        job.query(),
        messageBody(job.body(), reply),
        job.uploadUrl(),
        job.bytes(),
        job.headers(),
        job.files(),
        reply == null ? 0 : reply.expiresAt(),
        reply != null,
        job.replySource(),
        true);
  }

  private OutboundStore.GroupReply groupReply(Job job) {
    var source = job.replySource();
    return source != null && source.scene() == Scene.GROUP && job.replyReserved()
        ? groupReply(source, job.automaticReply())
        : null;
  }

  private void checkPending(Submission submission) {
    if (!running.get()) throw new CancellationException("Runtime stopped");
    if (submission != null) submission.checkActive();
  }

  private static PlatformException notReplayed() {
    return new PlatformException(
        "Outbound request cancelled or interrupted; not replayed",
        0,
        "NOT_REPLAYED",
        "",
        true,
        null);
  }

  private void checkTarget(Job job) {
    observer.check(job);
    var api = apis.get(job.bot());
    if (api != null && api.limits() != null && job.uploadUrl() == null)
      api.limits().checkTarget(job.method(), job.path(), job.body());
  }

  private ApiResponse transmit(Job job, AtomicLong generation, Submission submission,
      AtomicBoolean admittedOnce, AtomicReference<OutboundLimits.SwitchRead> setting, AtomicBoolean refused,
      boolean continuing) throws Exception {
    var group = groupReply(job);
    var reply =
        group == null
            ? null
            : new OutboundStore.Reply(
                QqJson.string(job.body().get("msg_id")),
                (int) QqJson.number(job.body().get("msg_seq"), 0),
                job.expiresAt());
    var before =
        new DirectQqApi.QueuedTransmission() {
          public void check() {
            checkPending(submission);
            checkTarget(job);
            if (job.expiresAt() > 0 && System.currentTimeMillis() >= job.expiresAt()) {
              if (job.uploadUrl() != null) throw QqMediaUploads.expired();
              if (job.body().containsKey("event_id")) throw noticeExpired();
              throw new PlatformException(
                  "Passive reply expired before transmission", 0, "REPLY_EXPIRED", "", true, null);
            }
          }

          public boolean ready() {
            return queue.healthy();
          }

          public boolean replyReserved() {
            return job.replyReserved();
          }

          public void checkBeforeCharge() {
            if (admittedOnce.get() || !job.replyReserved()) return;
            check();
            if (group != null) store.checkGroupReply(group, reply, System.currentTimeMillis());
            else {
              var chat = passiveMessageTarget(job.bot(), job.method(), job.path());
              if (chat != null)
                store.checkReply(chat.key(), (String) job.body().get("msg_id"), System.currentTimeMillis());
            }
          }

          public void rejectedReply() {
            refused.set(true);
          }

          public void capture(OutboundLimits.SwitchRead read) {
            setting.set(read);
          }

          public CompletableFuture<HttpResponse<String>> send(
              Supplier<CompletableFuture<HttpResponse<String>>> transport, boolean targetRequest) {
            check();
            if (targetRequest && !notified) {
              observer.starting(job);
              notified = true;
            }
            return submission == null ? transport.get() : submission.send(transport, targetRequest);
          }

          private boolean notified;

          public void run() {
            check();
            if (admittedOnce.get()) throw notReplayed();
            // Waiting jobs remain PENDING. Only an admitted HTTP call becomes STARTED.
            boolean started;
            if (continuing) {
              long admitted = store.continueStarted(job.id(), group, reply, System.currentTimeMillis());
              generation.set(admitted);
              started = admitted >= 0;
            } else if (group == null) started = store.start(job.id());
            else {
              long admitted =
                  store.startGroupReply(job.id(), group, reply, System.currentTimeMillis());
              generation.set(admitted);
              started = admitted >= 0;
            }
            if (!started) throw notReplayed();
            admittedOnce.set(true);
          }
        };
    before.check();
    before.checkBeforeCharge();
    var api = apis.get(job.bot());
    if (job.uploadUrl() != null)
      return api.uploadPart(
              job.uploadUrl(), Base64.getDecoder().decode(job.bytes()), job.headers(), before)
          .toCompletableFuture()
          .get();
    if (!job.files().isEmpty()) {
      Map<String, String> fields = new LinkedHashMap<>();
      job.body().forEach((k, v) -> fields.put(k, String.valueOf(v)));
      return api.multipart(job.method(), job.path(), fields, job.files(), before)
          .toCompletableFuture()
          .get();
    }
    return api.execute(job.method(), job.path(), job.query(), job.body(), before);
  }

  public void cancel(String owner, BotId bot) {
    pending.forEach(
        (id, submission) -> {
          var job = submission.job;
          if (job.owner().equals(owner) && job.bot().equals(bot)) submission.cancel();
        });
    store.cancel(bot.key(), owner);
  }

  public String backend() {
    return queue.backend();
  }

  public boolean healthy() {
    return queue.healthy();
  }

  public void close() {
    running.set(false);
    workers.shutdownNow();
    try {
      workers.awaitTermination(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    pending
        .values()
        .forEach(
            submission ->
                submission.result.completeExceptionally(
                    new CancellationException("Runtime stopped")));
    pending.clear();
    lanes.clear();
    queue.close();
  }
}
