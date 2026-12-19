package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

class RetryAndStreamTest {
  @TempDir Path temp;
  private final BotId bot = new BotId("retry", "production");
  private final Queue<Integer> codes = new ConcurrentLinkedQueue<>();
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<Long> delays = new ArrayList<>();
  private final ExecutorService httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
  private final AtomicReference<Gate> next = new AtomicReference<>();
  private final List<String> authorizations = new CopyOnWriteArrayList<>();

  private static final class Gate {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Map<String, Object> result;

    Gate(Map<String, Object> result) {
      this.result = result;
    }
  }

  private Gate pause(Map<String, Object> result) {
    var gate = new Gate(result);
    assertTrue(next.compareAndSet(null, gate));
    return gate;
  }

  private final AtomicInteger tokens = new AtomicInteger();
  private HttpServer server;
  private URI base;
  private DirectQqApi api;
  private BotCredentials credentials;
  private JdbcDatabase db;
  private OutboundLimits limits;

  @BeforeEach
  void setup() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(httpWorkers);
    server.createContext("/", exchange -> {
      try (exchange) {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        int status = 200;
        Map<String, Object> result;
        if (path.equals("/app/getAppAccessToken")) {
          result = Map.of("access_token", "token-" + tokens.incrementAndGet());
        } else {
          requests.add(exchange.getRequestURI() + " " + body);
          authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
          Gate gate = next.getAndSet(null);
          Integer code = gate == null ? codes.poll() : null;
          if (path.equals("/limited")) status = 429;
          else if (path.equals("/cos")) status = 401;
          else if (Integer.valueOf(429).equals(code)) status = 429;
          result = code == null || code == 0 ? Map.of("id", "stream")
              : Map.of("err_code", code, "code", 11253);
          if (gate != null) {
            gate.entered.countDown();
            try {
              if (!gate.release.await(5, TimeUnit.SECONDS)) throw new AssertionError("gate timeout");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return;
            }
            result = gate.result;
          }
        }
        byte[] response = QqJson.write(result).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
      }
    });
    server.start();
    base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    credentials = new BotCredentials(bot, "secret", base, Duration.ofSeconds(3));
    db = new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve("retry.db"), "", "");
    limits = new OutboundLimits(bot, new RouteCatalog(), OutboundLimits.Policy.defaults(),
        new JdbcQuotaStore(db), Clock.systemUTC());
    api = new DirectQqApi(credentials, new RouteCatalog(), java.net.http.HttpClient.newHttpClient(),
        limits, delays::add);
  }

  @AfterEach
  void close() {
    server.stop(0);
    httpWorkers.shutdownNow();
    db.close();
  }

  private MemoryEventQueue memory() {
    return new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 10, "", false)));
  }

  private MessageEvent message(boolean group) {
    var raw = new LinkedHashMap<String, Object>();
    raw.put("id", "mid");
    raw.put("timestamp", Instant.now().toString());
    raw.put("content", "hello");
    if (group) raw.put("group_openid", "g");
    raw.put("author", group ? Map.of("member_openid", "member") : Map.of("user_openid", "u"));
    return (MessageEvent) new QqEventCodec().normalize(bot,
        Map.of("t", group ? "GROUP_MESSAGE_CREATE" : "C2C_MESSAGE_CREATE", "d", raw));
  }

  private static void rejected(CompletionStage<ApiResponse> stage, Class<?> type) {
    var failure = assertThrows(ExecutionException.class,
        () -> stage.toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertInstanceOf(type, failure.getCause());
  }

  private static <T> T instrument(Class<T> type, T delegate, java.util.function.Consumer<String> after) {
    return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
        (proxy, method, args) -> {
          try {
            Object result = method.invoke(delegate, args);
            after.accept(method.getName());
            return result;
          } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
          }
        }));
  }

  private JdbcDirectory directory() {
    return new JdbcDirectory(db, List.of(new BotPolicy(bot, 1, 10, "", false)));
  }

  @Test
  void earlierSuccessfulQueryDoesNotSuppressLaterRefusal() throws Exception {
    overlappingSwitchRequests(true);
  }

  @Test
  void earlierRefusalDoesNotInvalidateLaterSuccessfulQuery() throws Exception {
    overlappingSwitchRequests(false);
  }

  private void overlappingSwitchRequests(boolean queryFirst) throws Exception {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var owned = queue.owned("plugin", bot);
      var self = observations.botSelf(bot, owned);
      for (boolean user : List.of(true, false)) {
        String send = user ? "/v2/users/u/messages" : "/v2/groups/g/messages";
        String query = user ? "/v2/users/u/info" : "/v2/groups/g/bot_state";
        int code = user ? 40054013 : 40034105;
        var enabled = Map.<String, Object>of("allow_proactive_msg", true, "member_openid", "self");
        var refused = Map.<String, Object>of("err_code", code);
        var firstGate = pause(queryFirst ? enabled : refused);
        var first = queryFirst ? owned.raw("GET", query, Map.of(), Map.of())
            : owned.raw("POST", send, Map.of(), Map.of("content", "first"));
        assertTrue(firstGate.entered.await(3, TimeUnit.SECONDS));
        var secondGate = pause(queryFirst ? refused : enabled);
        var second = queryFirst ? owned.raw("POST", send, Map.of(), Map.of("content", "second"))
            : owned.raw("GET", query, Map.of(), Map.of());
        try {
          assertTrue(secondGate.entered.await(3, TimeUnit.SECONDS));
          firstGate.release.countDown();
          if (queryFirst) first.toCompletableFuture().get(3, TimeUnit.SECONDS);
          else rejected(first, PlatformException.class);
          assertFalse(second.toCompletableFuture().isDone());
          if (queryFirst) limits.checkTarget("POST", send, Map.of());
          else assertThrows(PlatformException.class, () -> limits.checkTarget("POST", send, Map.of()));
        } finally {
          firstGate.release.countDown();
          secondGate.release.countDown();
        }
        if (queryFirst) rejected(second, PlatformException.class);
        else second.toCompletableFuture().get(3, TimeUnit.SECONDS);
        if (user) {
          var profile = directory.find(new Identity(bot, EntityType.USER, "user_openid", "u")).orElseThrow();
          assertEquals(!queryFirst, profile.fields().get("allow_proactive_msg"));
        } else if (queryFirst) assertFalse(self.cached().groups().containsKey("g"));
        else assertEquals(true, self.cached().groups().get("g").allowProactiveMsg());
        int before = requests.size();
        var third = owned.raw("POST", send, Map.of(), Map.of("content", "third"));
        if (queryFirst) rejected(third, PlatformException.class);
        else third.toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertEquals(before + (queryFirst ? 0 : 1), requests.size());
      }
    }
  }

  @Test
  void ordinaryCommitAndFirstVerificationCanBothLoseTheirResponses() throws Exception {
    lostCommitAndVerification(false, false);
  }

  @Test
  void elevatedGroupCommitAndFirstVerificationCanBothLoseTheirResponses() throws Exception {
    lostCommitAndVerification(true, false);
  }

  @Test
  void rejectedOfferCommitAndFirstVerificationCanBothLoseTheirResponses() throws Exception {
    lostCommitAndVerification(false, true);
  }

  private void lostCommitAndVerification(boolean group, boolean rejectOffer) throws Exception {
    var delegate = new JdbcOutboundStore(db);
    var source = message(group);
    if (group) {
      long now = System.currentTimeMillis();
      delegate.observeGroupReply(source.chat().key(), "mid", now, now + 60000, true, "admin", true, null);
    }
    var finishes = new AtomicInteger();
    var verifications = new AtomicInteger();
    var callbacks = new ConcurrentHashMap<String, Integer>();
    var acknowledgements = new AtomicInteger();
    var store = instrument(OutboundStore.class, delegate, method -> {
      if (method.equals(group ? "tryFinishGroupReply" : "tryFinish") && finishes.incrementAndGet() == 1)
        throw new IllegalStateException("lost commit response");
      if (method.equals("finished") && verifications.incrementAndGet() == 1)
        throw new IllegalStateException("lost verification response");
    });
    var backend = memory();
    var transport = new EventQueue() {
      private boolean reject = rejectOffer;
      public boolean offer(BotId id, String payload) {
        if (!reject) return backend.offer(id, payload);
        reject = false;
        return false;
      }
      public Delivery poll(BotId id, Duration timeout) throws InterruptedException {
        return backend.poll(id, timeout);
      }
      public void acknowledge(Delivery delivery) {
        backend.acknowledge(delivery);
        acknowledgements.incrementAndGet();
      }
      public String backend() { return backend.backend(); }
      public boolean healthy() { return backend.healthy(); }
      public void close() { backend.close(); }
    };
    try (var queue = new OutboundQueue(transport, store, Map.of(bot, api),
        (job, response, error) -> callbacks.merge(job.id(), 1, Integer::sum),
        Map.of(bot, "admin"), (id, union) -> false)) {
      var messaging = new QqMessaging("plugin", bot, queue);
      for (int i = 0; i < 2; i++) {
        var body = MessagePayload.text("send " + i);
        var sent = group ? messaging.reply(source, body) : messaging.send(source.chat(), body);
        if (rejectOffer && i == 0) {
          var error = assertThrows(ExecutionException.class,
              () -> sent.toCompletableFuture().get(3, TimeUnit.SECONDS));
          assertEquals("QUEUE_UNAVAILABLE", assertInstanceOf(PlatformException.class, error.getCause()).code());
        } else sent.toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertEquals(i + 1, finishes.get());
        assertEquals(2, verifications.get());
        assertEquals(i + 1, callbacks.size());
        assertTrue(callbacks.values().stream().allMatch(count -> count == 1));
        assertEquals(i + (rejectOffer ? 0 : 1), acknowledgements.get());
        assertEquals(acknowledgements.get(), requests.size());
      }
    }
  }

  @Test
  void lostOfferResponseOnlyNotifiesTheWinningSettlement() throws Exception {
    var backend = memory();
    var delivered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var acknowledged = new CountDownLatch(1);
    var callbacks = new AtomicInteger();
    var transport = new EventQueue() {
      public boolean offer(BotId id, String payload) {
        assertTrue(backend.offer(id, payload));
        return false;
      }
      public Delivery poll(BotId id, Duration timeout) throws InterruptedException {
        var delivery = backend.poll(id, timeout);
        if (delivery != null) {
          delivered.countDown();
          release.await(5, TimeUnit.SECONDS);
        }
        return delivery;
      }
      public void acknowledge(Delivery delivery) {
        backend.acknowledge(delivery);
        acknowledged.countDown();
      }
      public String backend() { return backend.backend(); }
      public boolean healthy() { return backend.healthy(); }
      public void close() { backend.close(); }
    };
    try (var queue = new OutboundQueue(transport, new JdbcOutboundStore(db), Map.of(bot, api),
        (job, response, error) -> callbacks.incrementAndGet())) {
      var sent = queue.owned("plugin", bot).raw("POST", "/v2/users/u/messages", Map.of(),
          Map.of("content", "lost offer"));
      rejected(sent, PlatformException.class);
      assertTrue(delivered.await(3, TimeUnit.SECONDS));
      assertEquals(1, callbacks.get());
      release.countDown();
      assertTrue(acknowledged.await(3, TimeUnit.SECONDS));
      assertEquals(0, tokens.get());
      assertEquals(1, callbacks.get());
      assertTrue(requests.isEmpty());
    } finally {
      release.countDown();
    }
  }

  @Test
  void permanentPreCommitFailureLeavesDeliveryUnacknowledgedAndReleasesLane() throws Exception {
    var backend = new JdbcOutboundStore(db);
    var failingId = new AtomicReference<String>();
    var failures = new AtomicInteger();
    var callbacks = new AtomicInteger();
    var acknowledgements = new AtomicInteger();
    var store = (OutboundStore) java.lang.reflect.Proxy.newProxyInstance(
        OutboundStore.class.getClassLoader(), new Class<?>[]{OutboundStore.class}, (proxy, method, args) -> {
          if (method.getName().equals("tryFinish")) {
            failingId.compareAndSet(null, (String) args[0]);
            if (failingId.get().equals(args[0])) {
              failures.incrementAndGet();
              throw new IllegalStateException("commit unavailable");
            }
          }
          return method.invoke(backend, args);
        });
    var transport = instrument(EventQueue.class, memory(), method -> {
      if (method.equals("acknowledge")) acknowledgements.incrementAndGet();
    });
    try (var queue = new OutboundQueue(transport, store, Map.of(bot, api),
        (job, response, error) -> callbacks.incrementAndGet())) {
      var owned = queue.owned("plugin", bot);
      String path = "/v2/users/u/messages";
      var first = owned.raw("POST", path, Map.of(), Map.of("content", "first"));
      var second = owned.raw("POST", path, Map.of(), Map.of("content", "second"));
      var failure = assertThrows(ExecutionException.class,
          () -> first.toCompletableFuture().get(4, TimeUnit.SECONDS));
      assertEquals("SETTLEMENT_FAILED", assertInstanceOf(PlatformException.class, failure.getCause()).code());
      second.toCompletableFuture().get(4, TimeUnit.SECONDS);
      assertEquals(3, failures.get());
      assertEquals(1, callbacks.get());
      assertEquals(1, acknowledgements.get());
      assertEquals(2, requests.size());
      assertTrue(requests.getFirst().contains("first"));
      assertTrue(requests.getLast().contains("second"));
      assertFalse(backend.start(failingId.get()));
    }
  }

  @Test
  void elevatedGroupCompletionIsVerifiedAfterLostCommitResponse() throws Exception {
    var source = message(true);
    var delegate = new JdbcOutboundStore(db);
    long now = System.currentTimeMillis();
    delegate.observeGroupReply(source.chat().key(), "mid", now, now + 60000, true, "admin", true, null);
    var finishes = new AtomicInteger();
    var verified = new AtomicInteger();
    var callbacks = new AtomicInteger();
    var store = instrument(OutboundStore.class, delegate, method -> {
      if (method.equals("tryFinishGroupReply")) {
        finishes.incrementAndGet();
        throw new IllegalStateException("lost group commit response");
      }
      if (method.equals("finished")) verified.incrementAndGet();
    });
    try (var queue = new OutboundQueue(memory(), store, Map.of(bot, api),
        (job, response, error) -> callbacks.incrementAndGet(), Map.of(bot, "admin"), (id, union) -> false)) {
      new QqMessaging("plugin", bot, queue).reply(source, MessagePayload.text("elevated"))
          .toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(1, requests.size());
      assertEquals(1, finishes.get());
      assertEquals(1, verified.get());
      assertEquals(1, callbacks.get());
    }
  }

  @Test
  void queuedMessagesBindToTheRelationshipAtFirstSend() throws Exception {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, true));
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var owned = queue.owned("plugin", bot);
      for (boolean user : List.of(true, false)) {
        String path = user ? "/v2/users/u/messages" : "/v2/groups/g/messages";
        var target = user ? new Identity(bot, EntityType.USER, "user_openid", "u")
            : new Identity(bot, EntityType.GROUP, "group_openid", "g");
        var failure = Map.<String, Object>of("err_code", user ? 40054004 : 40034101);
        var oldGate = pause(failure);
        var first = owned.raw("POST", path, Map.of(), Map.of("content", "old"));
        assertTrue(oldGate.entered.await(3, TimeUnit.SECONDS));
        var newGate = pause(failure);
        var second = owned.raw("POST", path, Map.of(), Map.of("content", "queued"));
        try {
          assertFalse(second.toCompletableFuture().isDone());
          Event restored = user ? message(false) : new QqEventCodec().normalize(bot,
              Map.of("t", "GROUP_ADD_ROBOT", "d", Map.of("group_openid", "g")));
          directory.observe(restored);
          observations.observe(restored);
          oldGate.release.countDown();
          rejected(first, PlatformException.class);
          assertTrue(newGate.entered.await(3, TimeUnit.SECONDS));
          assertFalse(directory.unavailable(target));
        } finally {
          oldGate.release.countDown();
          newGate.release.countDown();
        }
        rejected(second, PlatformException.class);
        assertTrue(directory.unavailable(target));
        rejected(owned.raw("POST", path, Map.of(), Map.of("content", "blocked")), PlatformException.class);
      }
      assertEquals(4, requests.size());
    }
  }

  @Test
  void queuedPassiveReplyCannotReuseContextRemovedDuringRecovery() throws Exception {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var source = message(false);
      queue.observe(source);
      var gate = pause(Map.of("id", "first"));
      var first = queue.owned("plugin", bot).raw("POST", "/v2/users/u/messages", Map.of(),
          Map.of("content", "first"));
      assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
      var queued = new QqMessaging("plugin", bot, queue).reply(source, MessagePayload.text("old"));
      directory.loseRelation(new Identity(bot, EntityType.USER, "user_openid", "u"));
      directory.observe(new QqEventCodec().normalize(bot,
          Map.of("t", "FRIEND_ADD", "d", Map.of("openid", "u"))));
      gate.release.countDown();
      first.toCompletableFuture().get(5, TimeUnit.SECONDS);
      rejected(queued, PlatformException.class);
      assertEquals(1, requests.size());
    }
  }

  private static void pauseConsumer(CountDownLatch entered, CountDownLatch release) {
    entered.countDown();
    try {
      if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("consumer timeout");
    } catch (InterruptedException shutdown) {
      Thread.currentThread().interrupt();
      throw new CancellationException();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2, 3})
  void durableRedeliveryAfterAnyRefusalOnlyAcknowledges(int breakpoint) throws Exception {
    var paused = new CountDownLatch(1);
    var rejected = new AtomicInteger();
    var delegate = new JdbcOutboundStore(db);
    var store = instrument(OutboundStore.class, delegate, name -> {
      if (name.equals("retryRejectedReply") && rejected.incrementAndGet() == breakpoint)
        pauseConsumer(paused, new CountDownLatch(1)); // Interrupted by simulated process shutdown.
    });
    var original = new AtomicReference<String>();
    var ack = new CountDownLatch(1);
    class Durable implements EventQueue {
      final MemoryEventQueue backend = memory();
      public String backend() { return "redis"; }
      public boolean healthy() { return true; }
      public boolean offer(BotId id, String payload) {
        original.set(payload);
        return backend.offer(id, payload);
      }
      public Delivery poll(BotId id, Duration timeout) throws InterruptedException {
        return backend.poll(id, timeout);
      }
      public void acknowledge(Delivery delivery) { ack.countDown(); }
      public void close() { backend.close(); }
    }
    var source = message(false);
    for (int i = 1; i <= 4; i++)
      delegate.rememberReply(source.chat().key(), "older" + i, System.currentTimeMillis() + i * 60000L, 4);
    codes.addAll(List.of(40034005, 40034005, 40034005));
    try (var queue = new OutboundQueue(new Durable(), store, Map.of(bot, api), (j, r, e) -> {})) {
      queue.observe(source);
      new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("test"));
      assertTrue(paused.await(5, TimeUnit.SECONDS));
      assertEquals("STARTED", db.jdbc.queryForObject("SELECT state FROM astra_outbound", String.class));
    }
    assertEquals(1, ack.getCount());
    var replay = new Durable();
    assertTrue(replay.offer(bot, original.get()));
    try (var queue = new OutboundQueue(replay, delegate, Map.of(bot, api), (j, r, e) -> {})) {
      assertTrue(ack.await(5, TimeUnit.SECONDS));
      assertEquals("INTERRUPTED", db.jdbc.queryForObject("SELECT state FROM astra_outbound", String.class));
      assertEquals(breakpoint, requests.size());
      assertTrue(requests.stream().allMatch(r -> r.contains("msg_id")));
    }
  }

  @Test
  void cancellationBetweenCandidatesSettlesAndReleasesTrackingOnce() throws Exception {
    var paused = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var settled = new CountDownLatch(1);
    var count = new AtomicInteger();
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, true));
    var observer = instrument(OutboundQueue.Observer.class, observations, name -> {
      if (name.equals("after")) {
        count.incrementAndGet();
        settled.countDown();
      }
    });
    var store = instrument(OutboundStore.class, new JdbcOutboundStore(db), name -> {
      if (name.equals("retryRejectedReply")) pauseConsumer(paused, resume);
    });
    try (var queue = new OutboundQueue(memory(), store, Map.of(bot, api), observer)) {
      var source = message(false);
      queue.observe(source);
      store.rememberReply(source.chat().key(), "older", System.currentTimeMillis() + 60000, 4);
      codes.add(40034005);
      var sent = new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("test"));
      try {
        assertTrue(paused.await(5, TimeUnit.SECONDS));
        queue.cancel("plugin", bot);
        assertEquals("STARTED", db.jdbc.queryForObject("SELECT state FROM astra_outbound", String.class));
      } finally {
        resume.countDown();
      }
      assertTrue(settled.await(5, TimeUnit.SECONDS));
      assertTrue(sent.toCompletableFuture().isCompletedExceptionally());
      assertEquals("CANCELLED", db.jdbc.queryForObject("SELECT state FROM astra_outbound", String.class));
      assertEquals("CANCELLED", db.jdbc.queryForObject("SELECT processing_state FROM astra_history", String.class));
      String id = db.jdbc.queryForObject("SELECT job_id FROM astra_outbound", String.class);
      directory.settleRelation(new Identity(bot, EntityType.USER, "user_openid", "u"), id,
          () -> fail("relationship tracking leaked"));
    }
    assertEquals(1, count.get());
    assertEquals(1, requests.size());
  }

  @Test
  void switchNoticesIgnoreFutureLastSeenAndDoNotCreateProfiles() {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    var user = new Identity(bot, EntityType.USER, "user_openid", "u");
    var future = Instant.ofEpochMilli(System.currentTimeMillis() + 600000);
    for (boolean existing : List.of(false, true)) {
      if (existing) directory.upsert(user, Map.of("nickname", "Alice", "allow_proactive_msg", false),
          "test", future, null, null, true);
      for (boolean enabled : List.of(true, false)) {
        var event = new QqEventCodec().normalize(bot, Map.of("t",
            enabled ? "C2C_MSG_RECEIVE" : "C2C_MSG_REJECT", "d", Map.of("openid", "u")));
        observations.observe(event);
        limits.observe(event);
        if (!existing) assertTrue(directory.find(user).isEmpty());
        else {
          var profile = directory.find(user).orElseThrow();
          assertEquals(future, profile.lastSeen());
          assertEquals(enabled, profile.fields().get("allow_proactive_msg"));
          assertEquals("Alice", profile.fields().get("nickname"));
        }
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void secondCandidateKeepsItsPairAcrossTokenRefreshOrServerFailure(boolean refresh) throws Exception {
    var after = new AtomicInteger();
    var store = new JdbcOutboundStore(db);
    try (var queue = new OutboundQueue(memory(), store, Map.of(bot, api),
        (job, response, error) -> after.incrementAndGet())) {
      var source = message(false);
      store.rememberReply(source.chat().key(), "older", System.currentTimeMillis() + 60000, 4);
      queue.observe(source);
      codes.addAll(List.of(40034005, refresh ? 40011027 : 50000001, refresh ? 0 : 40034128));
      var sent = new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("test"));
      if (refresh) sent.toCompletableFuture().get(5, TimeUnit.SECONDS);
      else rejected(sent, PlatformException.class);
      assertEquals(3, requests.size());
      assertTrue(requests.get(0).contains("mid"));
      assertTrue(requests.get(1).contains("older"));
      assertEquals(requests.get(1), requests.get(2));
      assertEquals(refresh ? 2 : 1, tokens.get());
      assertEquals(1, after.get());
    }
  }

  @Test
  void c2cNoticesUpdateStoredProfileAndSupersedePendingReads() throws Exception {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    var user = new Identity(bot, EntityType.USER, "user_openid", "u");
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var owned = queue.owned("plugin", bot);
      pause(Map.of("allow_proactive_msg", true, "nickname", "Alice", "avatar", "pic")).release.countDown();
      owned.raw("GET", "/v2/users/u/info", Map.of(), Map.of()).toCompletableFuture().get(3, TimeUnit.SECONDS);
      assertEquals(true, directory.find(user).orElseThrow().fields().get("allow_proactive_msg"));
      codes.add(40054013);
      rejected(owned.raw("POST", "/v2/users/u/messages", Map.of(), Map.of("content", "hi")), PlatformException.class);
      assertEquals(false, directory.find(user).orElseThrow().fields().get("allow_proactive_msg"));
      for (boolean enabled : List.of(true, false)) {
        var gate = pause(Map.of("allow_proactive_msg", !enabled));
        var read = owned.raw("GET", "/v2/users/u/info", Map.of(), Map.of());
        try {
          assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
          var event = new QqEventCodec().normalize(bot, Map.of("t",
              enabled ? "C2C_MSG_RECEIVE" : "C2C_MSG_REJECT", "d", Map.of("openid", "u")));
          observations.observe(event);
          limits.observe(event);
          var fields = directory.find(user).orElseThrow().fields();
          assertEquals(enabled, fields.get("allow_proactive_msg"));
          assertEquals("Alice", fields.get("nickname"));
          assertEquals("pic", fields.get("avatar"));
        } finally {
          gate.release.countDown();
        }
        read.toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertEquals(enabled, directory.find(user).orElseThrow().fields().get("allow_proactive_msg"));
      }
    }
  }

  @Test
  void lateRefusalBetweenSwitchAdvanceAndProfileUpdateCannotDisableUser() throws Exception {
    var directory = directory();
    var user = new Identity(bot, EntityType.USER, "user_openid", "u");
    directory.upsert(user, Map.of("allow_proactive_msg", true), "test", Instant.now(), null, null, true);
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    String path = "/v2/users/u/messages";
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var gate = pause(Map.of("err_code", 40054013));
      var old = queue.owned("plugin", bot).raw("POST", path, Map.of(), Map.of("content", "old"));
      var notice = new QqEventCodec().normalize(bot,
          Map.of("t", "C2C_MSG_RECEIVE", "d", Map.of("openid", "u")));
      try {
        assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
        limits.observe(notice);
      } finally {
        gate.release.countDown();
      }
      rejected(old, PlatformException.class);
      assertEquals(true, directory.find(user).orElseThrow().fields().get("allow_proactive_msg"));
      observations.observe(notice);
      limits.checkTarget("POST", path, Map.of());
      assertEquals(true, directory.find(user).orElseThrow().fields().get("allow_proactive_msg"));
    }
  }

  @Test
  void lateSwitchRefusalCannotOverrideAnEnableNotificationOrNewQuery() throws Exception {
    var directory = directory();
    var observations = new ApiObservations(directory, new JdbcHistory(db, false));
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observations)) {
      var owned = queue.owned("plugin", bot);
      var self = observations.botSelf(bot, owned);
      for (boolean user : List.of(true, false)) {
        String path = user ? "/v2/users/u/messages" : "/v2/groups/g/messages";
        String query = user ? "/v2/users/u/info" : "/v2/groups/g/bot_state";
        for (boolean notification : List.of(true, false)) {
          var gate = pause(Map.of("err_code", user ? 40054013 : 40034105));
          var first = owned.raw("POST", path, Map.of(), Map.of("content", "old"));
          assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
          try {
            if (notification) {
              var event = new QqEventCodec().normalize(bot, Map.of(
                  "t", user ? "C2C_MSG_RECEIVE" : "GROUP_BOT_PROACTIVE_MSG_CHANGE",
                  "d", user ? Map.of("openid", "u") : Map.of("group_openid", "g", "allow_proactive_msg", true)));
              observations.observe(event);
              limits.observe(event);
            } else {
              pause(Map.of("allow_proactive_msg", true, "member_openid", "self")).release.countDown();
              owned.raw("GET", query, Map.of(), Map.of()).toCompletableFuture().get(3, TimeUnit.SECONDS);
            }
          } finally {
            gate.release.countDown();
          }
          rejected(first, PlatformException.class);
          if (!notification) {
            if (user) assertEquals(true, directory.find(new Identity(bot, EntityType.USER,
                "user_openid", "u")).orElseThrow().fields().get("allow_proactive_msg"));
            else assertEquals(true, self.cached().groups().get("g").allowProactiveMsg());
          }
          int before = requests.size();
          owned.raw("POST", path, Map.of(), Map.of("content", "new")).toCompletableFuture()
              .get(5, TimeUnit.SECONDS);
          assertEquals(before + 1, requests.size());
        }
      }
    }
  }

  @Test
  void switchQueryCapturesVersionOnlyAfterWaitingForHttpPermit() throws Exception {
    var waiting = new CountDownLatch(1);
    var checking = new AtomicBoolean();
    var quotas = instrument(QuotaStore.class, new JdbcQuotaStore(db), method -> {
      if (checking.get() && method.equals("check")) waiting.countDown();
    });
    var defaults = OutboundLimits.Policy.defaults();
    var single = new OutboundLimits(bot, new RouteCatalog(), new OutboundLimits.Policy(
        defaults.certification(), 1, defaults.dayZone(), defaults.cooldown(), List.of()), quotas);
    var client = new DirectQqApi(credentials, new RouteCatalog(), single);
    client.execute("GET", "/warm", Map.of(), Map.of());
    Future<ApiResponse> query;
    try (var permit = single.acquire("GET", "/hold", Map.of(), false, () -> {})) {
      checking.set(true);
      pause(Map.of("allow_proactive_msg", true)).release.countDown();
      query = httpWorkers.submit(() -> client.execute("GET", "/v2/users/u/info", Map.of(), Map.of()));
      assertTrue(waiting.await(3, TimeUnit.SECONDS));
      assertEquals(1, requests.size());
      single.observe(new QqEventCodec().normalize(bot,
          Map.of("t", "C2C_MSG_REJECT", "d", Map.of("openid", "u"))));
      assertThrows(PlatformException.class, () -> single.checkTarget("POST", "/v2/users/u/messages", Map.of()));
    }
    query.get(5, TimeUnit.SECONDS);
    client.execute("POST", "/v2/users/u/messages", Map.of(), Map.of("content", "ok"));
    assertEquals(3, requests.size());
  }

  @Test
  void localReplyLossRechecksActiveBlockBeforeFallingBack() throws Exception {
    var source = message(true);
    var delegate = new JdbcOutboundStore(db);
    var checks = new AtomicInteger();
    var store = instrument(OutboundStore.class, delegate, name -> {
      if (!name.equals("checkGroupReply") || checks.incrementAndGet() != 1) return;
      long now = System.currentTimeMillis();
      delegate.observeGroupReply(source.chat().key(), "at", now + 1000, now + 60000,
          false, "", null, null);
      limits.feedback("POST", "/v2/groups/g/messages", Map.of(), 400, Map.of(),
          Map.of("err_code", 40034146), false);
      throw new PlatformException("mode changed", 0, "REPLY_UNAVAILABLE", "", true, null);
    });
    try (var queue = new OutboundQueue(memory(), store, Map.of(bot, api), (job, result, error) -> {})) {
      queue.observe(source);
      var sent = new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("hello"));
      var failure = assertThrows(ExecutionException.class,
          () -> sent.toCompletableFuture().get(5, TimeUnit.SECONDS));
      assertEquals("ACTIVE_DAILY_LIMIT", assertInstanceOf(PlatformException.class, failure.getCause()).code());
      assertEquals(1, checks.get());
      assertTrue(requests.isEmpty());
    }
  }

  @Test
  void activeBlockOnlyExemptsAnEstablishedStreamContinuation() {
    String stream = "/v2/users/u/stream_messages";
    api.execute("POST", stream, Map.of(), Map.of("index", 0, "input_state", 1));
    limits.feedback("POST", "/v2/users/u/messages", Map.of(), 400, Map.of(),
        Map.of("err_code", 40054013), false);
    for (var forged : List.of(Map.<String, Object>of("stream_msg_id", "junk", "index", 1),
        Map.<String, Object>of("stream_msg_id", "stream", "index", 0),
        Map.<String, Object>of("stream_msg_id", 7, "index", 1)))
      assertThrows(PlatformException.class, () -> limits.checkTarget("POST", stream, forged));
    var finalChunk = Map.<String, Object>of("stream_msg_id", "stream", "index", 1, "input_state", 20);
    api.execute("POST", stream, Map.of(), finalChunk);
    assertEquals(2, requests.size());
    assertThrows(PlatformException.class, () -> limits.checkTarget("POST", stream, finalChunk));
  }

  @Test
  void postCommitFailureObserverExceptionsAndLostAcknowledgementDoNotRepeatSettlement()
      throws Exception {
    var starts = new AtomicInteger();
    var finishes = new AtomicInteger();
    var verifications = new AtomicInteger();
    var callbacks = new ConcurrentHashMap<String, Integer>();
    var acknowledged = new CountDownLatch(3);
    var store = instrument(OutboundStore.class, new JdbcOutboundStore(db), name -> {
      if (name.equals("startGroupReply")) starts.incrementAndGet();
      if (name.equals("tryFinish") && finishes.incrementAndGet() == 1)
        throw new IllegalStateException("lost commit response");
      if (name.equals("finished")) verifications.incrementAndGet();
    });
    var transport = instrument(EventQueue.class, memory(), name -> {
      if (name.equals("acknowledge")) {
        acknowledged.countDown();
        if (acknowledged.getCount() == 2) throw new IllegalStateException("lost acknowledgement");
      }
    });
    try (var queue = new OutboundQueue(transport, store, Map.of(bot, api), (job, result, error) -> {
      callbacks.merge(job.id(), 1, Integer::sum);
      throw new IllegalStateException("persistent observer failure");
    })) {
      var source = message(true);
      queue.observe(source);
      var messaging = new QqMessaging("plugin", bot, queue);
      codes.addAll(List.of(50055007, 0));
      messaging.reply(source, MessagePayload.text("first")).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(1, starts.get());
      assertEquals(1, finishes.get());
      assertEquals(1, verifications.get());
      assertEquals(2, requests.size());
      assertEquals(requests.getFirst(), requests.getLast());
      messaging.reply(source, MessagePayload.text("second")).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertTrue(acknowledged.await(4, TimeUnit.SECONDS));
      assertEquals(2, starts.get());
      assertEquals(2, finishes.get());
      assertEquals(2, callbacks.size());
      assertTrue(callbacks.values().stream().allMatch(count -> count == 1));
      assertEquals(3, requests.size());
    }
  }

  @Test
  void firstObserverFailureDoesNotReplayItsCallback() throws Exception {
    var after = new AtomicInteger();
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api),
        (job, result, error) -> {
          if (after.incrementAndGet() == 1) throw new IllegalStateException("first callback");
        })) {
      for (int i = 0; i < 2; i++)
        queue.owned("plugin", bot).raw("GET", "/read", Map.of(), Map.of())
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(2, after.get());
      assertEquals(2, requests.size());
    }
  }

  @Test
  void markdownStyleWireFormat() {
    var plain = new MessagePayload.Markdown(null, null, "hello", null, null);
    assertEquals(Map.of("content", "hello"), plain.toMap());
    var styled = plain.hideAvatarAndCenter();
    assertEquals(styled, plain.withStyle(MessagePayload.Markdown.Style.of("hide_avatar_and_center")));
    assertEquals("""
        {"msg_type":2,"markdown":{"content":"hello","style":{"layout":"hide_avatar_and_center"}}}""",
        QqJson.write(MessagePayload.markdown(styled, null).toMap()));
    assertThrows(IllegalArgumentException.class, () -> MessagePayload.Markdown.Style.of(null));
    assertThrows(IllegalArgumentException.class, () -> MessagePayload.Markdown.Style.of(" "));
  }

  @Test
  void markdownStyleCheckedBeforeClaimAndTransport() throws Exception {
    var queued = new AtomicInteger();
    var observed = new AtomicInteger();
    var observer = new OutboundQueue.Observer() {
      public void check(OutboundQueue.Job job) { observed.incrementAndGet(); }
      public void checkRelation(ChatRef target) { observed.incrementAndGet(); }
      public void before(OutboundQueue.Job job) { queued.incrementAndGet(); }
      public void after(OutboundQueue.Job job, ApiResponse response, Throwable error) {
        observed.incrementAndGet();
      }
    };
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observer)) {
      var owned = queue.owned("test", bot);
      var messaging = new QqMessaging("test", bot, queue);
      var source = message(false);
      queue.observe(source);
      var group = (MessageEvent) new QqEventCodec().normalize(bot, Map.of("t", "GROUP_MESSAGE_CREATE",
          "d", Map.of("id", "group-mid", "group_openid", "g", "timestamp", Instant.now().toString(),
              "content", "hello", "author", Map.of("member_openid", "member", "user_openid", "u"))));
      queue.observe(group);
      var payload = MessagePayload.markdown(
          new MessagePayload.Markdown(null, null, "hello", null, true).hideAvatarAndCenter(),
          new MessagePayload.Keyboard("keyboard", null)).reference(new MessagePayload.Reference("ref", true));
      var styled = payload.toMap();
      var node = QqJson.MAPPER.createObjectNode().put("content", "hello");
      node.putObject("style").put("layout", "hide_avatar_and_center");
      for (Object markdown : List.of(node, payload.markdown())) {
        Map<String, Object> body = Map.of("msg_type", 2, "markdown", markdown);
        rejected(api.raw("POST", "/v2/groups/g/messages", Map.of(), body), IllegalArgumentException.class);
        rejected(messaging.reply(group, body), IllegalArgumentException.class);
        var passive = new LinkedHashMap<>(body);
        passive.put("msg_id", "group-mid");
        rejected(owned.raw("POST", "/v2/groups/g/messages", Map.of(), passive),
            IllegalArgumentException.class);
        rejected(owned.call("v2_groups_group_openid_messages.post", Map.of("group_openid", "g"),
            Map.of(), passive), IllegalArgumentException.class);
      }
      var invalid = new ArrayList<Map<String, Object>>();
      var badNode = node.deepCopy();
      badNode.putObject("style").put("layout", 123);
      invalid.add(Map.of("msg_type", 2, "markdown", badNode));
      invalid.add(Map.of("msg_type", 2, "markdown", node, "suggest_prompt",
          QqJson.MAPPER.createArrayNode().add(QqJson.MAPPER.createObjectNode().put("text", 123))));
      for (Object bad : Arrays.asList(null, "bad", Map.of(), Map.of("layout", 1), Map.of("layout", " "),
          Collections.singletonMap("layout", null), Map.of("layout", "x", "extra", 1))) {
        var md = new LinkedHashMap<String, Object>();
        md.put("content", "hello");
        md.put("style", bad);
        invalid.add(Map.of("msg_type", 2, "markdown", md));
      }
      invalid.add(Map.of("msg_type", 0, "markdown", styled.get("markdown")));
      invalid.add(Map.of("msg_type", 2, "markdown", styled.get("markdown"), "media", Map.of()));
      for (var body : invalid) {
        rejected(api.raw("POST", "/v2/users/u/messages", Map.of(), body), IllegalArgumentException.class);
        rejected(messaging.reply(source, body), IllegalArgumentException.class);
        rejected(messaging.send(source.chat(), body), IllegalArgumentException.class);
        rejected(messaging.replyPrivately(group, "u", body), IllegalArgumentException.class);
        var passive = new LinkedHashMap<>(body);
        passive.put("msg_id", "mid");
        rejected(owned.raw("POST", "/v2/users/u/messages", Map.of(), passive), IllegalArgumentException.class);
        rejected(owned.call("v2_users_user_openid_messages.post", Map.of("user_openid", "u"),
            Map.of(), passive), IllegalArgumentException.class);
      }
      rejected(messaging.reply(group, payload), IllegalArgumentException.class);
      rejected(messaging.send(group.chat(), payload), IllegalArgumentException.class);
      for (Scene scene : List.of(Scene.CHANNEL, Scene.CHANNEL_DM)) {
        var chat = new ChatRef(bot, scene, "c", "guild");
        var event = new MessageEvent(new EventData("key", "MESSAGE_CREATE", "id", chat,
            source.actor(), Instant.now(), Map.of()), source.message());
        rejected(messaging.reply(event, styled), IllegalArgumentException.class);
        rejected(messaging.send(chat, styled), IllegalArgumentException.class);
      }
      for (String path : List.of("/v2/groups/g/messages", "/channels/c/messages", "/dms/d/messages")) {
        rejected(owned.raw("POST", path, Map.of(), styled), IllegalArgumentException.class);
        assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), styled));
      }
      rejected(owned.call("send", Map.of("channel_id", "c"), Map.of(), styled), IllegalArgumentException.class);
      rejected(owned.call("dms.post.dms_guild_id_messages", Map.of("guild_id", "d"), Map.of(), styled),
          IllegalArgumentException.class);
      rejected(owned.call("v2_groups_group_openid_messages.post", Map.of("group_openid", "g"),
          Map.of(), styled), IllegalArgumentException.class);
      var fields = Map.of("markdown", QqJson.write(styled.get("markdown")));
      rejected(api.multipart("POST", "/v2/users/u/messages", fields, Map.of()), IllegalArgumentException.class);
      rejected(owned.multipart("POST", "/v2/users/u/messages", fields, Map.of()), IllegalArgumentException.class);
      assertEquals(0, queued.get());
      assertEquals(0, observed.get());
      assertTrue(requests.isEmpty());
      var combined = payload.withSuggestionTexts(List.of("next"));
      messaging.reply(source, combined).toCompletableFuture().get(5, TimeUnit.SECONDS);
      var raw = new LinkedHashMap<>(combined.toMap());
      raw.put("markdown", Map.of("content", "hello", "style", node.get("style"),
          "force_verify_image_resource", true));
      raw.put("suggest_prompt", QqJson.MAPPER.createArrayNode()
          .add(QqJson.MAPPER.createObjectNode().put("text", "next")));
      messaging.replyPrivately(group, "u", raw).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(2, requests.size());
      for (String request : requests) {
        assertTrue(request.startsWith("/v2/users/u/messages "));
        var sent = QqJson.map(request.split(" ", 2)[1]);
        assertEquals(1, sent.get("msg_seq"));
        var md = QqJson.object(sent.get("markdown"));
        assertEquals("hide_avatar_and_center", QqJson.object(md.get("style")).get("layout"));
        assertEquals(true, md.get("force_verify_image_resource"));
        assertEquals(List.of(Map.of("text", "next")), sent.get("suggest_prompt"));
        assertEquals(Map.of("id", "keyboard"), sent.get("keyboard"));
        assertEquals(Map.of("message_id", "ref", "ignore_get_message_error", true),
            sent.get("message_reference"));
      }
    }
  }

  @Test
  void invalidSuggestionBodiesNeverReachClaimOrQueue() throws Exception {
    var queued = new AtomicInteger();
    var observer = new OutboundQueue.Observer() {
      public void before(OutboundQueue.Job job) { queued.incrementAndGet(); }
      public void after(OutboundQueue.Job job, ApiResponse response, Throwable error) {}
    };
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api), observer)) {
      var owned = queue.owned("test", bot);
      var messaging = new QqMessaging("test", bot, queue);
      var source = message(false);
      queue.observe(source);
      for (var invalid : List.of(
          Map.of("msg_type", 0, "content", "x", "input_notify", Map.of("input_type", 1)),
          Map.of("msg_type", 2, "markdown", Map.of("template_id", 1, "custom_template_id", "t")),
          Map.of("msg_type", 2, "markdown", Map.of("template_id", 1, "content", "x")),
          Map.of("msg_type", 2, "markdown", Map.of("custom_template_id", " ", "content", "x")))) {
        var body = new LinkedHashMap<String, Object>(invalid);
        body.put("suggest_prompt", List.of(Map.of("text", "next")));
        rejected(messaging.reply(source, body), IllegalArgumentException.class);
        body.put("msg_id", "mid");
        rejected(owned.raw("POST", "/v2/users/u/messages", Map.of(), body), IllegalArgumentException.class);
        rejected(owned.call("v2_users_user_openid_messages.post", Map.of("user_openid", "u"),
            Map.of(), body), IllegalArgumentException.class);
      }
      assertEquals(0, queued.get());
      assertTrue(requests.isEmpty());
      messaging.reply(source, MessagePayload.text("valid")).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(1, queued.get());
      assertEquals(1, QqJson.map(requests.getFirst().split(" ", 2)[1]).get("msg_seq"));
    }
  }

  @Test
  void blockedTargetsRejectQueuedAutomaticAndSpoofedActiveMessages() throws Exception {
    try (var queue = new OutboundQueue(memory(), new JdbcOutboundStore(db), Map.of(bot, api),
        (job, result, error) -> {})) {
      var owned = queue.owned("plugin", bot);
      var messaging = new QqMessaging("plugin", bot, queue);
      for (int code : List.of(40034105, 40034146, 40054013, 40034145)) {
        boolean user = code == 40054013 || code == 40034145;
        String id = "target-" + code;
        var chat = new ChatRef(bot, user ? Scene.C2C : Scene.GROUP, id, "");
        String path = "/v2/" + (user ? "users/" : "groups/") + id + "/messages";
        String operation = user ? "v2_users_user_openid_messages.post" : "v2_groups_group_openid_messages.post";
        var params = Map.of(user ? "user_openid" : "group_openid", id);
        int before = requests.size();
        var first = pause(Map.of("err_code", code));
        var sending = owned.raw("POST", path, Map.of(), Map.of("content", "first"));
        assertTrue(first.entered.await(3, TimeUnit.SECONDS));
        var queued = messaging.send(chat, MessagePayload.text("waiting"));
        assertFalse(queued.toCompletableFuture().isDone());
        first.release.countDown();
        rejected(sending, PlatformException.class);
        rejected(queued, PlatformException.class);
        var forged = Map.<String, Object>of("msg_type", 0, "content", "x", "stream_msg_id", "junk");
        rejected(owned.raw("POST", path, Map.of(), forged), PlatformException.class);
        rejected(owned.call(operation, params, Map.of(), forged), PlatformException.class);
        rejected(messaging.send(chat, MessagePayload.text("automatic")), PlatformException.class);
        for (Object bad : List.of(7, Map.of("id", "m"), List.of("m")))
          for (String key : List.of("msg_id", "event_id"))
            rejected(owned.raw("POST", path, Map.of(), Map.of(key, bad)), IllegalArgumentException.class);
        assertEquals(before + 1, requests.size());
        owned.raw("POST", path, Map.of(), Map.of("event_id", "event")).toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
        assertEquals(before + 2, requests.size());
      }
    }
  }

  @Test
  void twoExpiredCredentialsStopAfterOneRefreshAnd429OverridesBusinessCode() {
    codes.addAll(List.of(40011027, 40011027));
    assertThrows(PlatformException.class, () -> api.execute("GET", "/read", Map.of(), Map.of()));
    assertEquals(2, requests.size());
    assertEquals(2, tokens.get());
    codes.add(50055007);
    assertEquals(429, assertThrows(PlatformException.class,
        () -> api.execute("GET", "/limited", Map.of(), Map.of())).status());
    assertEquals(3, requests.size());
    assertTrue(delays.isEmpty());
  }

  @Test
  void lateHttpRejectionCannotDiscardTheOtherRequestsNewCredential() throws Exception {
    var gate = pause(Map.of("err_code", 40011027));
    var older = httpWorkers.submit(() -> api.execute("GET", "/older", Map.of(), Map.of()));
    assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
    try {
      codes.add(40011027);
      api.execute("GET", "/newer", Map.of(), Map.of());
    } finally {
      gate.release.countDown();
    }
    older.get(5, TimeUnit.SECONDS);
    assertEquals(List.of("QQBot token-1", "QQBot token-1", "QQBot token-2", "QQBot token-2"),
        authorizations);
    assertEquals(2, tokens.get());
  }

  @Test
  void switchReadsCannotUndoNewerNotificationsOrRefusals() throws Exception {
    for (boolean user : List.of(true, false)) {
      String query = user ? "/v2/users/u/info" : "/v2/groups/g/bot_state";
      String send = user ? "/v2/users/u/messages" : "/v2/groups/g/messages";
      for (boolean enabled : List.of(false, true)) {
        var gate = pause(Map.of("allow_proactive_msg", !enabled));
        var older = httpWorkers.submit(() -> api.execute("GET", query, Map.of(), Map.of()));
        assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
        try {
          String type = user ? enabled ? "C2C_MSG_RECEIVE" : "C2C_MSG_REJECT"
              : "GROUP_BOT_PROACTIVE_MSG_CHANGE";
          limits.observe(new QqEventCodec().normalize(bot, Map.of("t", type, "d",
              user ? Map.of("openid", "u") : Map.of("group_openid", "g", "allow_proactive_msg", enabled))));
        } finally {
          gate.release.countDown();
        }
        older.get(5, TimeUnit.SECONDS);
        if (enabled) limits.checkTarget("POST", send, Map.of());
        else assertThrows(PlatformException.class, () -> limits.checkTarget("POST", send, Map.of()));
      }
      var late = pause(Map.of("allow_proactive_msg", true));
      var read = httpWorkers.submit(() -> api.execute("GET", query, Map.of(), Map.of()));
      assertTrue(late.entered.await(3, TimeUnit.SECONDS));
      limits.feedback("POST", send, Map.of(), 400, Map.of(), Map.of("code", user ? 40054013 : 40034105), false);
      late.release.countDown();
      read.get(5, TimeUnit.SECONDS);
      assertThrows(PlatformException.class, () -> limits.checkTarget("POST", send, Map.of()));
      pause(Map.of("allow_proactive_msg", true)).release.countDown();
      api.execute("GET", query, Map.of(), Map.of());
      limits.checkTarget("POST", send, Map.of());
    }
  }

  @Test
  void failedStreamChunkCanBeRetriedWithoutConcurrentOrCrossUserReuse() throws Exception {
    String path = "/v2/users/u/stream_messages";
    api.execute("POST", "/v2/users/%75/stream_messages", Map.of(), Map.of("input_state", 1));
    assertEquals(0, QqJson.map(requests.getFirst().split(" ", 2)[1]).get("index"));
    var body = Map.<String, Object>of("stream_msg_id", "stream", "index", 1, "input_state", 1);
    assertThrows(IllegalArgumentException.class,
        () -> api.execute("POST", "/v2/users/v/stream_messages", Map.of(), body));
    var gate = pause(Map.of("err_code", 40113004));
    var pending = httpWorkers.submit(() -> api.execute("POST", path, Map.of(), body));
    assertTrue(gate.entered.await(3, TimeUnit.SECONDS));
    try {
      assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), body));
    } finally {
      gate.release.countDown();
    }
    assertInstanceOf(PlatformException.class, assertThrows(ExecutionException.class, pending::get).getCause());
    api.call("v2_users_user_openid_stream_messages.post", Map.of("user_openid", "u"), Map.of(), body)
        .toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertEquals(3, requests.size());
    for (String field : List.of("suggest_prompt", "input_state", "stream_msg_id", "index", "content_type"))
      assertInstanceOf(IllegalArgumentException.class, assertThrows(CompletionException.class,
          () -> api.multipart("POST", "/v2/users/u/messages", Map.of(field, "bad"), Map.of())
              .toCompletableFuture().join()).getCause());
    assertEquals(3, requests.size());
  }

  @Test
  void cancellationDuringBackoffStopsTheNextAttempt() throws Exception {
    var waiting = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var stopped = new CountDownLatch(1);
    var client = new DirectQqApi(credentials, new RouteCatalog(), java.net.http.HttpClient.newHttpClient(),
        limits, delay -> {
          waiting.countDown();
          resume.await(5, TimeUnit.SECONDS);
        });
    try (var queue = new OutboundQueue(new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 5, "", false))),
        new JdbcOutboundStore(db), Map.of(bot, client), (job, result, error) -> stopped.countDown())) {
      codes.add(50055007);
      var future = queue.owned("plugin", bot).raw("GET", "/read", Map.of(), Map.of()).toCompletableFuture();
      assertTrue(waiting.await(5, TimeUnit.SECONDS));
      future.cancel(true);
      resume.countDown();
      assertTrue(stopped.await(5, TimeUnit.SECONDS));
      assertEquals(1, requests.size());
    } finally {
      resume.countDown();
    }
  }

  @Test
  void platformSwitchRejectionRetainsOriginalCodeAndBlocksNextActiveRequest() {
    String path = "/v2/users/u/messages";
    codes.add(40054013);
    assertEquals("40054013", assertThrows(PlatformException.class,
        () -> api.execute("POST", path, Map.of(), Map.of("content", "hello"))).code());
    assertEquals("ACTIVE_MESSAGE_DISABLED", assertThrows(PlatformException.class,
        () -> api.execute("POST", path, Map.of(), Map.of("content", "again"))).code());
    api.execute("POST", path, Map.of(), Map.of("event_id", "event"));
    assertEquals(2, requests.size());
  }

  @Test
  void retriesOnlyDocumentedCodesWithOneSharedBudget() {
    codes.addAll(List.of(50000000, 59999999, 50055007));
    assertEquals("50055007", assertThrows(PlatformException.class,
        () -> api.execute("GET", "/read", Map.of(), Map.of())).code());
    assertEquals(3, requests.size());
    assertEquals(2, delays.size());
    assertTrue(delays.getFirst() >= 1000 && delays.getFirst() <= 1250);
    assertTrue(delays.getLast() >= 2000 && delays.getLast() <= 2250);
    codes.addAll(List.of(40011027, 50055007, 40011027));
    assertThrows(PlatformException.class, () -> api.execute("GET", "/read", Map.of(), Map.of()));
    assertEquals(6, requests.size());
    assertEquals(2, tokens.get());
    for (int code : List.of(40034005, 40034128, 40113004, 11253, 429)) {
      int before = requests.size();
      codes.add(code);
      assertThrows(PlatformException.class, () -> api.execute("GET", "/read", Map.of(), Map.of()));
      assertEquals(before + 1, requests.size());
    }
  }

  @Test
  void staleRejectionAndExternal401DoNotInvalidateFreshCredential() {
    var manager = new TokenManager(credentials, java.net.http.HttpClient.newHttpClient());
    String old = manager.token();
    manager.invalidateIfMatches(old);
    String fresh = manager.token();
    CompletableFuture.runAsync(() -> manager.invalidateIfMatches(old)).join();
    assertEquals(fresh, manager.token());
    api.execute("GET", "/read", Map.of(), Map.of());
    int count = tokens.get();
    assertThrows(CompletionException.class, () -> api.uploadPart(base + "/cos", new byte[]{1}, Map.of())
        .toCompletableFuture().join());
    api.execute("GET", "/read", Map.of(), Map.of());
    assertEquals(count, tokens.get());
  }

  @Test
  void queueStartsOnceAndReusesExactSequenceAndBody() throws Exception {
    var store = new JdbcOutboundStore(db);
    var chat = new ChatRef(bot, Scene.C2C, "u", "");
    store.rememberReply(chat.key(), "mid", System.currentTimeMillis() + 60000, 4);
    var starting = new AtomicInteger();
    var after = new AtomicInteger();
    var observer = new OutboundQueue.Observer() {
      public void starting(OutboundQueue.Job job) { starting.incrementAndGet(); }
      public void after(OutboundQueue.Job job, ApiResponse result, Throwable error) { after.incrementAndGet(); }
    };
    try (var queue = new OutboundQueue(new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 5, "", false))),
        store, Map.of(bot, api), observer)) {
      var owned = queue.owned("plugin", bot);
      assertThrows(CompletionException.class, () -> owned.raw("POST", "/v2/users/u/messages",
          Map.of(), Map.of("msg_id", "mid", "suggest_prompt", List.of())).toCompletableFuture().join());
      codes.addAll(List.of(40011027, 50055007, 0));
      owned.raw("POST", "/v2/users/u/messages", Map.of("q", "a b"),
          Map.of("msg_id", "mid", "msg_type", 0, "content", "hello")).toCompletableFuture()
          .get(5, TimeUnit.SECONDS);
      assertEquals(3, requests.size());
      assertEquals(1, new HashSet<>(requests).size());
      assertTrue(requests.getFirst().contains("msg_seq"));
      assertEquals(1, starting.get());
      assertEquals(1, after.get());
      assertEquals(2, tokens.get());
      assertNotNull(store.claimReply(chat.key(), "mid", System.currentTimeMillis(), 2));
    }
    store.reserve("crash", bot.key(), "plugin");
    assertTrue(store.start("crash"));
    store.recover(true);
    assertFalse(store.start("crash"));
  }

  @Test
  void writesWithoutDeduplicationAreNotReplayedOnServerFailure() {
    for (Map<String, Object> body : List.of(Map.<String, Object>of("content", "active"),
        Map.<String, Object>of("event_id", "event"), Map.<String, Object>of("msg_id", "alone"))) {
      codes.add(50055007);
      assertThrows(PlatformException.class,
          () -> api.execute("POST", "/v2/users/u/messages", Map.of(), body));
    }
    codes.add(50055007);
    assertThrows(PlatformException.class,
        () -> api.execute("POST", "/v2/users/u/stream_messages", Map.of(), Map.of("index", 0)));
    assertEquals(4, requests.size());
    assertTrue(delays.isEmpty());
  }

  @Test
  void rawSuggestionsAndStreamTransitionsAreCheckedBeforeTransport() {
    var suggested = MessagePayload.text("text").withSuggestionTexts(List.of("ask")).toMap();
    for (String path : List.of("/v2/groups/g/messages", "/channels/c/messages", "/dms/d/messages"))
      assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), suggested));
    for (Object bad : List.of(List.of(), List.of(Map.of("text", 1)), List.of(Map.of("text", " ")),
        List.of(Map.of("text", "x".repeat(21))), "wrong"))
      assertThrows(IllegalArgumentException.class, () -> api.execute("POST", "/v2/users/u/messages",
          Map.of(), Map.of("msg_type", 0, "content", "hello", "suggest_prompt", bad)));
    for (String field : List.of("media", "ark", "embed", "card", "image")) {
      var invalid = new HashMap<>(suggested);
      invalid.put(field, Map.of());
      assertThrows(IllegalArgumentException.class,
          () -> api.execute("POST", "/v2/users/u/messages", Map.of(), invalid));
    }
    String path = "/v2/users/u/stream_messages";
    for (int state : List.of(1, 10, 11, 99))
      assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(),
          Map.of("input_state", state, "suggest_prompt", suggested.get("suggest_prompt"))));
    for (var invalid : List.of(Map.<String, Object>of("input_state", 2),
        Map.<String, Object>of("input_mode", "overwrite"), Map.<String, Object>of("content_type", "card"),
        Map.<String, Object>of("index", 1), Map.<String, Object>of("stream_msg_id", "unknown"),
        Map.<String, Object>of("msg_id", "m", "event_id", "e")))
      assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), invalid));
    assertTrue(requests.isEmpty());
    api.execute("POST", "/v2/users/u/messages", Map.of(), suggested);
    api.execute("POST", "/v2/users/u/messages", Map.of(),
        Map.of("msg_type", 2, "markdown", Map.of("content", "hello"),
            "suggest_prompt", suggested.get("suggest_prompt")));
    var first = C2cStreamChunk.first("hello");
    var result = api.streamMessage("u", first).toCompletableFuture().join();
    var second = first.next(result, 1, " world", null);
    api.execute("POST", path, Map.of(), second.toMap());
    assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), second.toMap()));
    var pending = second.next(result, 11, "", null);
    api.execute("POST", path, Map.of(), pending.toMap());
    assertThrows(IllegalArgumentException.class,
        () -> api.execute("POST", path, Map.of(), pending.next(result, 10, "", null).toMap()));
    var done = pending.next(result, 20, "", List.of(MessagePayload.SuggestPrompt.of("next")));
    api.streamMessage("u", done).toCompletableFuture().join();
    assertThrows(IllegalArgumentException.class, () -> api.execute("POST", path, Map.of(), done.toMap()));
    for (int terminal : List.of(10, 20)) {
      api.streamMessage("u", first).toCompletableFuture().join();
      var last = first.next(result, terminal, "", null);
      api.streamMessage("u", last).toCompletableFuture().join();
      for (int state : List.of(1, 10, 11, 20))
        assertThrows(IllegalArgumentException.class,
            () -> api.execute("POST", path, Map.of(), last.next(result, state, "", null).toMap()));
    }
  }
}
