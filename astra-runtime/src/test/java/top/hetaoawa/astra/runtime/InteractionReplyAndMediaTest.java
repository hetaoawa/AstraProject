package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import top.hetaoawa.astra.core.*;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.api.annotation.OnNotice;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

class InteractionReplyAndMediaTest {
  private static final BotId BOT = new BotId("bot", "production");
  private static final BotId OTHER = new BotId("bot", "sandbox");
  private static final String TOKEN = "mock-bot-token";
  private static final String INNER = "INTERACTION_CREATE:button-id";
  private static final String OUTER = "INTERACTION_CREATE:outer-id";
  @TempDir Path temp;

  @Test
  void interactionUsesExplicitActorsAcrossScenesAndPreservesLegacyActor() {
    var runtime = runtime(URI.create("http://127.0.0.1:1"));
    try {
      for (var spec :
          List.of(
              new ActorCase(
                  "group", 1, "group_openid", "group_member_openid", "member_openid", Scene.GROUP),
              new ActorCase("c2c", 2, "user_openid", "user_openid", "user_openid", Scene.C2C),
              new ActorCase(
                  "guild", 0, "channel_id", "resolved", "guild_user_id", Scene.CHANNEL))) {
        var raw = new LinkedHashMap<String, Object>();
        raw.put("id", INNER);
        raw.put("scene", spec.scene());
        raw.put("chat_type", spec.chatType());
        raw.put(spec.target(), "target");
        raw.put("author", Map.of("id", "legacy"));
        if (spec.field().equals("resolved")) {
          raw.put("data", Map.of("resolved", Map.of("user_id", "operator")));
          raw.put("guild_id", "guild");
        } else {
          raw.put(spec.field(), "operator");
          raw.put(spec.kind().equals("member_openid") ? "op_member_openid" : "openid", "legacy");
        }
        var notice =
            (NoticeEvent) runtime.normalize(BOT, envelope("INTERACTION_CREATE", OUTER, raw));
        assertEquals(spec.expected(), notice.chat().scene());
        assertEquals(new Identity(BOT, EntityType.USER, spec.kind(), "operator"), notice.actor());
        var detail = assertInstanceOf(NoticePayload.Interaction.class, notice.details());
        assertEquals(INNER, detail.id());
        assertEquals(raw, detail.raw());
        assertEquals(notice, new QqEventCodec().decode(new QqEventCodec().encode(notice)));
      }
      var historical =
          (NoticeEvent)
              runtime.normalize(
                  BOT,
                  envelope(
                      "INTERACTION_CREATE",
                      OUTER,
                      Map.of(
                          "scene",
                          "group",
                          "group_openid",
                          "group",
                          "op_member_openid",
                          "legacy")));
      assertEquals("legacy", historical.actor().value());
      var missingNumber =
          (NoticeEvent)
              runtime.normalize(
                  BOT,
                  envelope(
                      "INTERACTION_CREATE", OUTER, Map.of("scene", "c2c", "user_openid", "user")));
      assertEquals(Scene.C2C, missingNumber.chat().scene());
      assertEquals("user", missingNumber.actor().value());
    } finally {
      runtime.destroy();
    }
  }

  @Test
  void replayNormalizesHistoricalInteractionAndHonorsCompletedLegacyKeys() throws Exception {
    var codec = new QqEventCodec();
    var oldChat = new ChatRef(BOT, Scene.SYSTEM, "bot", "");
    String interactionKey = Keys.join("event", oldChat.key(), "INTERACTION_CREATE", OUTER);
    var raw =
        Map.<String, Object>of(
            "scene",
            "c2c",
            "user_openid",
            "user",
            "id",
            INNER,
            "timestamp",
            "2026-07-20T00:00:00Z");
    var historical =
        new NoticeEvent(
            new EventData(
                interactionKey,
                "INTERACTION_CREATE",
                OUTER,
                oldChat,
                new Identity(BOT, EntityType.USER, "guild_user_id", "old-actor"),
                Instant.parse("2026-07-20T00:00:00Z"),
                raw));
    String queued = QqJson.write(Map.of("kind", "NoticeEvent", "data", historical.data()));
    var realTime = codec.normalize(BOT, envelope("INTERACTION_CREATE", OUTER, raw));
    var replayed = codec.decode(queued);
    assertEquals(realTime, replayed);
    assertEquals(interactionKey, replayed.key());
    assertEquals(new Identity(BOT, EntityType.USER, "user_openid", "user"), replayed.actor());

    var group = new ChatRef(BOT, Scene.GROUP, "g", "");
    var groupRaw = Map.<String, Object>of("id", "message-id", "msg_seq", 27, "group_openid", "g");
    var message =
        (MessageEvent) codec.normalize(BOT, envelope("GROUP_MESSAGE_CREATE", "", groupRaw));
    String legacyGroupKey = Keys.join("message", group.key(), "message-id", "27");
    var legacyMessage =
        new MessageEvent(
            new EventData(
                legacyGroupKey,
                "GROUP_MESSAGE_CREATE",
                "",
                group,
                message.actor(),
                message.data().occurredAt(),
                groupRaw),
            message.message());
    assertTrue(message.message().index().isEmpty());

    try (var db = database();
        var sessions = new SessionManager()) {
      var ledger = new JdbcLedger(db);
      for (Event old : List.of(historical, legacyMessage)) {
        ledger.prepare(old, List.of());
        ledger.finishEvent(old, "DONE");
      }
      var observed = new CopyOnWriteArrayList<String>();
      var processed = new CountDownLatch(2);
      var dispatcher =
          new Dispatcher(
              new HandlerRegistry(),
              ledger,
              event -> {
                observed.add(event.data().platformEventId());
                if (event.data().platformEventId().startsWith("sentinel")) processed.countDown();
              },
              sessions,
              (owner, bot) -> {
                throw new AssertionError("No handlers expected");
              });
      var policies = List.of(new BotPolicy(BOT, 4, 16, "", false));
      var inbound = new MemoryEventQueue(policies);
      try (var pump = new EventPump(inbound, codec, dispatcher, policies)) {
        assertTrue(inbound.offer(BOT, queued));
        assertTrue(pump.accept(realTime));
        assertTrue(pump.accept(message));
        assertTrue(
            pump.accept(
                codec.normalize(BOT, envelope("INTERACTION_CREATE", "sentinel-user", raw))));
        assertTrue(
            pump.accept(
                codec.normalize(
                    BOT,
                    envelope(
                        "GROUP_MESSAGE_CREATE",
                        "sentinel-group",
                        Map.of("id", "different-id", "group_openid", "g")))));
        assertTrue(processed.await(5, TimeUnit.SECONDS));
      }
      assertEquals(Set.of("sentinel-user", "sentinel-group"), Set.copyOf(observed));
      assertEquals(2, observed.size());
    }
  }

  @Test
  void interactionTargetAndMetadataConflictsNeverAllowPassiveReplies() throws Exception {
    var codec = new QqEventCodec();
    try (var mock = new Mock((request, exchange) -> json(exchange, 200, Map.of("id", "sent")));
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var messaging = new QqMessaging("plugin", BOT, queue);
      for (var raw :
          List.of(
              Map.of("scene", "guild", "chat_type", 2, "user_openid", "user"),
              Map.of("scene", "c2c", "chat_type", 1, "group_openid", "g"),
              Map.of("scene", "group", "chat_type", 1, "user_openid", "user"),
              Map.of(
                  "scene", "group", "chat_type", 2, "group_openid", "g", "op_member_openid", "old"),
              Map.of("scene", "c2c", "chat_type", 2, "group_openid", "g", "user_openid", "user"),
              Map.of("scene", "guild", "channel_id", "c", "group_member_openid", "member"),
              Map.of("chat_type", 9, "user_openid", "user"),
              Map.of("chat_type", 1))) {
        var data = new LinkedHashMap<String, Object>(raw);
        var event = (NoticeEvent) codec.normalize(BOT, envelope("INTERACTION_CREATE", OUTER, data));
        assertEquals(Scene.SYSTEM, event.chat().scene(), raw.toString());
        assertNull(event.actor(), raw.toString());
        assertEquals(
            "NOTICE_REPLY_UNSUPPORTED",
            platformFailure(messaging.replyText(event, "rejected")).code());
      }
      var genericAuthor =
          codec.normalize(
              BOT,
              envelope(
                  "INTERACTION_CREATE",
                  OUTER,
                  Map.of(
                      "scene",
                      "group",
                      "group_openid",
                      "g",
                      "author",
                      Map.of("id", "guild-user"))));
      assertEquals(Scene.GROUP, genericAuthor.chat().scene());
      assertNull(genericAuthor.actor());
      assertTrue(mock.requests(r -> r.path().endsWith("/messages")).isEmpty());
      for (var data :
          List.of(
              Map.<String, Object>of("scene", "c2c", "chat_type", 2, "user_openid", "user"),
              Map.<String, Object>of("scene", "c2c", "user_openid", "user"),
              Map.<String, Object>of("chat_type", 1, "group_openid", "g"))) {
        var event = (NoticeEvent) codec.normalize(BOT, envelope("INTERACTION_CREATE", OUTER, data));
        await(messaging.replyText(event, "accepted"));
      }
      assertEquals(3, mock.requests(r -> r.path().endsWith("/messages")).size());
    }
  }

  @Test
  void runtimeExposesAcknowledgementAndNoticeReplyThroughThePluginContext() throws Exception {
    try (var mock = new Mock((request, exchange) -> json(exchange, 200, Map.of("id", "sent")))) {
      var runtime = runtime(mock.base());
      try {
        var plugin = new ReplyPlugin();
        runtime.registry().register(runtime.registry().scan("interaction-test", plugin));
        assertTrue(
            runtime.receive(notice(BOT, Scene.C2C, "INTERACTION_CREATE", OUTER, Instant.now())));
        assertEquals("sent", await(plugin.response).data().get("id"));
        var ack = mock.requests(r -> r.path().startsWith("/interactions/"));
        assertEquals(1, ack.size());
        assertEquals(Map.of("code", 4), ack.getFirst().json());
        assertEquals(
            OUTER,
            mock.requests(r -> r.path().equals("/v2/users/chat/messages"))
                .getFirst()
                .json()
                .get("event_id"));
      } finally {
        runtime.destroy();
      }
    }
  }

  public static final class ReplyPlugin implements AstraPlugin {
    final CompletableFuture<ApiResponse> response = new CompletableFuture<>();

    @OnNotice(types = "INTERACTION_CREATE")
    public CompletionStage<HandlerResult> onInteraction(NoticeEvent event, PluginContext context) {
      return context
          .api()
          .ackInteraction(event, InteractionAckResult.Code.NO_PERMISSION)
          .thenCompose(
              ack -> {
                assertEquals(InteractionAckResult.Status.CONFIRMED, ack.status());
                return context.messaging().replyText(event, "received");
              })
          .whenComplete(
              (result, failure) -> {
                if (failure == null) response.complete(result);
                else response.completeExceptionally(failure);
              })
          .thenApply(result -> HandlerResult.CONTINUE);
    }
  }

  private record ActorCase(
      String scene, int chatType, String target, String field, String kind, Scene expected) {}

  @Test
  void ackUsesInnerIdAndPluginCodeWithAtomicPerBotDeduplication() throws Exception {
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  if (request.path().endsWith("/rejected"))
                    json(exchange, 400, Map.of("code", 124, "message", "rejected"));
                  else json(exchange, 200, Map.of());
                });
        var db = database();
        var queue = queue(mock, db, BOT, OTHER)) {
      var directEvent = interaction(BOT, INNER);
      PlatformApi first = queue.owned("first", BOT);
      PlatformApi second = queue.owned("second", BOT);
      var attempts = new ArrayList<CompletableFuture<InteractionAckResult>>();
      for (int i = 0; i < 16; i++) {
        PlatformApi api = i % 2 == 0 ? first : second;
        attempts.add(
            CompletableFuture.supplyAsync(
                () ->
                    api.ackInteraction(directEvent, InteractionAckResult.Code.ADMIN_ONLY)
                        .toCompletableFuture()
                        .join()));
      }
      await(CompletableFuture.allOf(attempts.toArray(CompletableFuture[]::new)));
      assertEquals(
          1,
          attempts.stream()
              .filter(f -> f.join().status() == InteractionAckResult.Status.CONFIRMED)
              .count());
      assertEquals(
          15,
          attempts.stream()
              .filter(f -> f.join().status() == InteractionAckResult.Status.DUPLICATE)
              .count());
      assertEquals(
          InteractionAckResult.Status.CONFIRMED,
          await(
                  queue
                      .owned("first", OTHER)
                      .ackInteraction(
                          interaction(OTHER, "button-id"), InteractionAckResult.Code.NO_PERMISSION))
              .status());
      var requests = mock.requests(r -> r.path().equals("/interactions/button-id"));
      assertEquals(2, requests.size());
      assertEquals(List.of(5, 4), requests.stream().map(r -> r.json().get("code")).toList());
      assertTrue(requests.stream().allMatch(r -> r.method().equals("PUT")));
      var failed =
          await(
              first.ackInteraction(
                  interaction(BOT, "rejected"), InteractionAckResult.Code.FAILURE));
      assertEquals(InteractionAckResult.Status.FAILED, failed.status());
      assertEquals("124", assertInstanceOf(PlatformException.class, failed.failure()).code());
      assertEquals(
          InteractionAckResult.Status.DUPLICATE,
          await(
                  second.ackInteraction(
                      interaction(BOT, "rejected"), InteractionAckResult.Code.SUCCESS))
              .status());
    }
  }

  @Test
  void ackRetriesAfterTokenFailureAndChecksPluginBeforeRefreshingToken() throws Exception {
    var tokenCalls = new AtomicInteger();
    try (var mock =
            new Mock(
                (request, exchange) -> json(exchange, 200, Map.of()),
                (request, exchange) -> {
                  if (tokenCalls.incrementAndGet() == 1) json(exchange, 401, Map.of("code", 4321));
                  else json(exchange, 200, Map.of("access_token", TOKEN, "expires_in", 7200));
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var caller = Thread.currentThread();
      var workerChecks = new AtomicInteger();
      var disabling =
          queue.owned(
              "disabling",
              BOT,
              () -> {
                if (Thread.currentThread() != caller && workerChecks.incrementAndGet() > 1)
                  throw new IllegalStateException("Plugin disabled");
              });
      var event = interaction(BOT, "token-retry");
      var code = InteractionAckResult.Code.SUCCESS;
      assertEquals(
          InteractionAckResult.Status.FAILED,
          await(disabling.ackInteraction(event, code)).status());
      assertEquals(0, tokenCalls.get());

      var second = queue.owned("second", BOT);
      var tokenFailure = await(second.ackInteraction(event, code));
      assertEquals(InteractionAckResult.Status.FAILED, tokenFailure.status());
      assertEquals(
          "4321", assertInstanceOf(PlatformException.class, tokenFailure.failure()).code());
      assertTrue(mock.requests(r -> r.path().equals("/interactions/token-retry")).isEmpty());
      assertEquals(
          InteractionAckResult.Status.CONFIRMED,
          await(second.ackInteraction(event, code)).status());
      assertEquals(2, tokenCalls.get());
      assertEquals(1, mock.requests(r -> r.path().equals("/interactions/token-retry")).size());
    }
  }

  @Test
  void ackRetriesAfterMemoryQueueRejectionAndRetainsUnknownOutcomes() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  if (request.path().equals("/blocker")) {
                    entered.countDown();
                    release.join();
                  }
                  if (!request.path().equals("/interactions/unknown"))
                    json(exchange, 200, Map.of());
                  // Closing without response headers leaves the transmitted PUT outcome unknown.
                });
        var db = database();
        var queue =
            new OutboundQueue(
                new MemoryEventQueue(List.of(new BotPolicy(BOT, 2, 1, "", false))),
                new JdbcOutboundStore(db),
                Map.of(BOT, direct(mock, BOT)),
                (j, r, e) -> {})) {
      var first = queue.owned("first", BOT);
      var other = queue.owned("other", BOT);
      var blocker = first.raw("GET", "/blocker", Map.of(), Map.of());
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var event = interaction(BOT, "retry");
        var local = await(first.ackInteraction(event, InteractionAckResult.Code.SUCCESS));
        assertEquals(InteractionAckResult.Status.FAILED, local.status());
        assertEquals(
            "QUEUE_UNAVAILABLE", assertInstanceOf(PlatformException.class, local.failure()).code());
        assertTrue(mock.requests(r -> r.path().startsWith("/interactions/")).isEmpty());

        release.complete(null);
        await(blocker);
        assertEquals(
            InteractionAckResult.Status.CONFIRMED,
            await(other.ackInteraction(event, InteractionAckResult.Code.SUCCESS)).status());
        assertEquals(1, mock.requests(r -> r.path().equals("/interactions/retry")).size());

        var unknown = interaction(BOT, "unknown");
        var failed = await(first.ackInteraction(unknown, InteractionAckResult.Code.SUCCESS));
        assertEquals(InteractionAckResult.Status.FAILED, failed.status());
        assertFalse(assertInstanceOf(PlatformException.class, failed.failure()).outcomeKnown());
        assertEquals(
            InteractionAckResult.Status.DUPLICATE,
            await(other.ackInteraction(unknown, InteractionAckResult.Code.SUCCESS)).status());
        assertEquals(1, mock.requests(r -> r.path().equals("/interactions/unknown")).size());
      } finally {
        release.complete(null);
      }
    }
  }

  @Test
  void ackCancellationDistinguishesWorkBeforeRegistrationFromStartedHttp() throws Exception {
    var checking = new CountDownLatch(1);
    var submit = new CompletableFuture<Void>();
    var reachedHttp = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  if (request.path().equals("/interactions/started")) {
                    reachedHttp.countDown();
                    release.join();
                    return;
                  }
                  json(exchange, 200, Map.of());
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var enabled = new AtomicBoolean(true);
      var checks = new AtomicInteger();
      var first =
          queue.owned(
              "first",
              BOT,
              () -> {
                if (!enabled.get()) throw new IllegalStateException("disabled");
                if (checks.incrementAndGet() == 2) {
                  checking.countDown();
                  submit.join();
                }
              });
      var event = interaction(BOT, "not-started");
      var attempt =
          CompletableFuture.supplyAsync(
                  () -> first.ackInteraction(event, InteractionAckResult.Code.SUCCESS))
              .thenCompose(x -> x);
      try {
        assertTrue(checking.await(5, TimeUnit.SECONDS));
        enabled.set(false);
        queue.cancel("first", BOT);
        submit.complete(null);
        assertEquals(InteractionAckResult.Status.FAILED, await(attempt).status());
        assertTrue(mock.requests(r -> r.path().equals("/interactions/not-started")).isEmpty());
        var other = queue.owned("other", BOT);
        assertEquals(
            InteractionAckResult.Status.CONFIRMED,
            await(other.ackInteraction(event, InteractionAckResult.Code.SUCCESS)).status());

        var started = interaction(BOT, "started");
        var sent = other.ackInteraction(started, InteractionAckResult.Code.SUCCESS);
        assertTrue(reachedHttp.await(5, TimeUnit.SECONDS));
        queue.cancel("other", BOT);
        assertEquals(InteractionAckResult.Status.FAILED, await(sent).status());
        assertEquals(
            InteractionAckResult.Status.DUPLICATE,
            await(
                    queue
                        .owned("third", BOT)
                        .ackInteraction(started, InteractionAckResult.Code.SUCCESS))
                .status());
        assertEquals(1, mock.requests(r -> r.path().equals("/interactions/started")).size());
      } finally {
        submit.complete(null);
        release.complete(null);
      }
    }
  }

  @Test
  void noticeRepliesUseOuterIdAndOnlyTheConversationWhitelist() throws Exception {
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  String id = String.valueOf(request.json().get("event_id"));
                  if (Set.of("40034025", "40034026").contains(id))
                    json(exchange, 400, Map.of("code", id));
                  else json(exchange, 200, Map.of("id", "sent"));
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      Messaging messaging = new QqMessaging("plugin", BOT, queue);
      var body = Map.<String, Object>of("content", "hello", "event_id", "caller-value");
      for (String type :
          List.of(
              "INTERACTION_CREATE",
              "GROUP_ADD_ROBOT",
              "GROUP_BOT_RECV_SCOPE_CHANGE",
              "FRIEND_ADD",
              "C2C_MSG_RECEIVE")) {
        Scene scene =
            type.startsWith("GROUP") || type.equals("INTERACTION_CREATE") ? Scene.GROUP : Scene.C2C;
        assertEquals(
            "sent",
            await(messaging.reply(notice(BOT, scene, type, OUTER, Instant.now()), body))
                .data()
                .get("id"));
      }
      assertEquals(
          "sent",
          await(
                  messaging.reply(
                      notice(BOT, Scene.C2C, "INTERACTION_CREATE", OUTER, Instant.now()), body))
              .data()
              .get("id"));
      for (var rejected :
          List.of(
              notice(BOT, Scene.GROUP, "FRIEND_ADD", OUTER, Instant.now()),
              notice(BOT, Scene.C2C, "GROUP_ADD_ROBOT", OUTER, Instant.now()),
              notice(BOT, Scene.GROUP, "GROUP_BOT_PROACTIVE_MSG_CHANGE", OUTER, Instant.now()),
              notice(BOT, Scene.GROUP, "GROUP_MSG_RECEIVE", OUTER, Instant.now()),
              notice(BOT, Scene.GROUP, "GROUP_BOT_PERMISSION_CHANGE", OUTER, Instant.now()),
              notice(BOT, Scene.GROUP, "GROUP_MEMBER_ROLE_CHANGE", OUTER, Instant.now()),
              notice(BOT, Scene.GROUP, "GROUP_MSG_REJECT", OUTER, Instant.now()),
              notice(BOT, Scene.CHANNEL, "INTERACTION_CREATE", OUTER, Instant.now()))) {
        assertEquals(
            "NOTICE_REPLY_UNSUPPORTED", platformFailure(messaging.reply(rejected, body)).code());
      }
      assertEquals(
          "NOTICE_REPLY_ID_MISSING",
          platformFailure(
                  messaging.reply(
                      notice(BOT, Scene.GROUP, "INTERACTION_CREATE", "", Instant.now()), body))
              .code());
      assertEquals(
          "NOTICE_REPLY_EXPIRED",
          platformFailure(
                  messaging.reply(
                      notice(
                          BOT,
                          Scene.GROUP,
                          "GROUP_ADD_ROBOT",
                          OUTER,
                          Instant.now().minusSeconds(31)),
                      body))
              .code());
      assertInstanceOf(
          IllegalArgumentException.class,
          failure(messaging.send(new ChatRef(BOT, Scene.GROUP, "chat", ""), body)));
      await(
          messaging.reply(
              notice(BOT, Scene.GROUP, "GROUP_ADD_ROBOT", OUTER, Instant.now().minusSeconds(31)),
              body,
              Duration.ofMinutes(1)));
      for (String code : List.of("40034025", "40034026")) {
        var result =
            platformFailure(
                messaging.reply(notice(BOT, Scene.C2C, "FRIEND_ADD", code, Instant.now()), body));
        assertEquals(code, result.code());
        assertTrue(result.getMessage().contains(code.endsWith("25") ? "invalid" : "expired"));
      }
      var sent = mock.requests(r -> r.path().endsWith("/messages"));
      assertEquals(9, sent.size());
      assertTrue(
          sent.subList(0, 7).stream()
              .allMatch(
                  r -> OUTER.equals(r.json().get("event_id")) && !r.json().containsKey("msg_id")));
      assertEquals("/v2/groups/chat/messages", sent.getFirst().path());
      assertEquals("/v2/users/chat/messages", sent.get(4).path());
    }
  }

  @Test
  void noticeCanExpireWhileWaitingInTheOutboundLane() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  entered.countDown();
                  assertTrue(release.await(5, TimeUnit.SECONDS));
                  json(exchange, 200, Map.of());
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var messaging = new QqMessaging("plugin", BOT, queue);
      try {
        var active =
            messaging.send(new ChatRef(BOT, Scene.GROUP, "chat", ""), MessagePayload.text("hold"));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Duration validity = Duration.ofMillis(800);
        var source = notice(BOT, Scene.GROUP, "GROUP_BOT_RECV_SCOPE_CHANGE", OUTER, Instant.now());
        var queued = messaging.reply(source, MessagePayload.text("queued"), validity);
        assertFalse(queued.toCompletableFuture().isDone());
        Thread.sleep(validity.plusMillis(100));
        release.countDown();
        await(active);
        assertEquals("NOTICE_REPLY_EXPIRED", platformFailure(queued).code());
        assertEquals(1, mock.requests(r -> r.path().endsWith("/messages")).size());
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void downloadsVoiceThroughRedirectWithoutCredentialsAndShowsNormalizedMetadata()
      throws Exception {
    byte[] audio = {7, 4, 1};
    try (var target =
            new Mock(
                (request, exchange) -> {
                  exchange.getResponseHeaders().add("Content-Type", "audio/wav");
                  binary(exchange, 200, audio);
                });
        var origin =
            new Mock(
                (request, exchange) -> {
                  exchange
                      .getResponseHeaders()
                      .add("Location", target.base() + "/audio?rkey=secret");
                  exchange.sendResponseHeaders(302, -1);
                })) {
      var api = direct(origin, BOT);
      await(api.raw("GET", "/warm-token", Map.of(), Map.of()));
      var attachment =
          InboundAttachment.from(
              Map.of(
                  "content_type",
                  "voice",
                  "url",
                  origin.base() + "/original?sig=secret",
                  "voice_wav_url",
                  origin.base() + "/wav?token=secret",
                  "size",
                  "5000000000",
                  "width",
                  -8,
                  "height",
                  "bad"));
      assertEquals(InboundAttachment.Kind.VOICE, attachment.kind());
      assertEquals(5_000_000_000L, attachment.size());
      assertNull(attachment.width());
      assertNull(attachment.height());
      assertFalse(attachment.toString().contains("secret"));
      var downloaded = await(api.downloadInbound(attachment, audio.length));
      assertArrayEquals(audio, downloaded.bytes());
      assertEquals("audio/wav", downloaded.contentType());
      assertEquals(200, downloaded.status());
      assertEquals(InboundAttachment.Variant.VOICE_WAV, downloaded.variant());
      assertEquals(
          InboundAttachment.Variant.ORIGINAL,
          await(api.downloadInbound(attachment, false, 4, Duration.ofSeconds(2))).variant());
      assertEquals(
          List.of("/wav", "/original"),
          origin.requests(r -> Set.of("/wav", "/original").contains(r.path())).stream()
              .map(Request::path)
              .toList());
      for (var request :
          origin.requests(r -> r.path().equals("/wav") || r.path().equals("/original")))
        assertAnonymous(request);
      assertEquals(2, target.requests(r -> true).size());
      for (var request : target.requests(r -> true)) assertAnonymous(request);
      assertEquals(
          "QQBot " + TOKEN,
          origin
              .requests(r -> r.path().equals("/warm-token"))
              .getFirst()
              .headers()
              .getFirst("Authorization"));
      assertEquals(
          InboundAttachment.Kind.IMAGE,
          InboundAttachment.from(Map.of("content_type", "image/png")).kind());
      assertEquals(
          InboundAttachment.Kind.VIDEO,
          InboundAttachment.from(Map.of("content_type", "video/mp4")).kind());
      assertEquals(
          InboundAttachment.Kind.AUDIO,
          InboundAttachment.from(Map.of("content_type", "audio/mpeg")).kind());
      assertEquals(
          InboundAttachment.Kind.FILE,
          InboundAttachment.from(Map.of("content_type", "file")).kind());
      assertEquals(
          "https", InboundAttachment.from(Map.of("url", "//example.test/a")).url().getScheme());
    }
  }

  @Test
  void queryOnlyRedirectKeepsTheEncodedResourcePathAndSendsNoAuthorization() throws Exception {
    byte[] audio = {1, 2, 3};
    var hops = new CopyOnWriteArrayList<String>();
    try (var mock =
        new Mock(
            (request, exchange) -> {
              var path = exchange.getRequestURI();
              hops.add(path.toString());
              assertAnonymous(request);
              if ("step=1".equals(path.getRawQuery())) {
                exchange.getResponseHeaders().add("Location", "?step=2&value=%2F");
                exchange.sendResponseHeaders(302, -1);
              } else binary(exchange, 200, audio);
            })) {
      var attachment =
          InboundAttachment.from(
              Map.of(
                  "content_type", "voice", "url", mock.base() + "/media/voice%20clip.wav?step=1"));
      assertArrayEquals(audio, await(direct(mock, BOT).downloadInbound(attachment, 8)).bytes());
      assertEquals(
          List.of("/media/voice%20clip.wav?step=1", "/media/voice%20clip.wav?step=2&value=%2F"),
          hops);
    }
  }

  @Test
  void inboundLimitsStreamingSizeAndTimeAndRedactsSignedUrls() throws Exception {
    try (var mock =
        new Mock(
            (request, exchange) -> {
              switch (request.path()) {
                case "/large" -> {
                  exchange.sendResponseHeaders(200, 0);
                  try {
                    exchange.getResponseBody().write(new byte[256]);
                  } catch (IOException expectedDisconnect) {
                    // The bounded subscriber may close the exchange as soon as the limit is
                    // crossed.
                  }
                }
                case "/stalled" -> {
                  exchange.sendResponseHeaders(200, 0);
                  var stream = exchange.getResponseBody();
                  try {
                    stream.write(1);
                    stream.flush();
                    Thread.sleep(900);
                  } catch (IOException expectedDisconnect) {
                    // The time budget can close the exchange during the write.
                  }
                }
                case "/loop" -> {
                  exchange.getResponseHeaders().add("Location", "/loop?sig=loop-secret");
                  exchange.sendResponseHeaders(302, -1);
                }
                case "/invalid" -> {
                  exchange
                      .getResponseHeaders()
                      .add("Location", "http://example.test/bad url?key=redirect-secret");
                  exchange.sendResponseHeaders(302, -1);
                }
                default -> json(exchange, 404, Map.of("message", "sig=server-secret"));
              }
            })) {
      var api = direct(mock, BOT);
      for (var check :
          Map.of(
                  "/large",
                  "MEDIA_TOO_LARGE",
                  "/stalled",
                  "MEDIA_TIMEOUT",
                  "/loop",
                  "MEDIA_REDIRECT",
                  "/invalid",
                  "MEDIA_DOWNLOAD",
                  "/missing",
                  "MEDIA_HTTP")
              .entrySet()) {
        var attachment =
            InboundAttachment.from(
                Map.of(
                    "url",
                    mock.base()
                        + check.getKey()
                        + "?rkey=rkey-secret&sig=signature-secret&token=token-secret"));
        var result =
            platformFailure(
                api.downloadInbound(
                    attachment,
                    true,
                    8,
                    check.getKey().equals("/stalled")
                        ? Duration.ofMillis(350)
                        : Duration.ofSeconds(3)));
        assertEquals(check.getValue(), result.code());
        assertFalse(result.toString().contains("secret"));
        assertFalse(result.toString().contains("http"));
        assertNull(result.getCause());
      }
      assertEquals(6, mock.requests(r -> r.path().equals("/loop")).size());
    }
  }

  @Test
  void markdownUploadUsesHashesPresignedPutAndWeakEtag() throws Exception {
    byte[] image = {1, 3, 5, 7};
    String etag = "0123456789abcdef0123456789abcdef";
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  switch (request.path()) {
                    case "/v2/media-images/prepare" ->
                        json(
                            exchange,
                            200,
                            Map.of(
                                "upload_id",
                                "upload",
                                "presigned_url",
                                base(exchange) + "/image",
                                "expires_in",
                                120));
                    case "/image" -> {
                      exchange.getResponseHeaders().add("ETag", "W/\"" + etag + "\"");
                      exchange.sendResponseHeaders(200, -1);
                    }
                    case "/v2/media-images/complete" ->
                        json(
                            exchange,
                            200,
                            Map.of(
                                "image_id",
                                "image",
                                "url",
                                "qqbot-media://image/v1/value",
                                "ttl",
                                7200));
                    default -> throw new AssertionError(request.path());
                  }
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var result =
          await(queue.owned("plugin", BOT).uploadMarkdownImage("image.png", "image/png", image));
      assertEquals(new MediaImageResult("image", "qqbot-media://image/v1/value", 7200L), result);
      var calls = mock.requests(r -> !r.path().startsWith("/app/"));
      assertEquals(
          List.of("/v2/media-images/prepare", "/image", "/v2/media-images/complete"),
          calls.stream().map(Request::path).toList());
      assertEquals(
          Map.of(
              "file_name",
              "image.png",
              "file_size",
              image.length,
              "content_type",
              "image/png",
              "md5",
              hash("MD5", image),
              "sha1",
              hash("SHA-1", image)),
          calls.get(0).json());
      assertEquals("PUT", calls.get(1).method());
      assertArrayEquals(image, calls.get(1).bytes());
      assertEquals("image/png", calls.get(1).headers().getFirst("Content-Type"));
      assertAnonymous(calls.get(1));
      assertEquals(Map.of("upload_id", "upload", "md5", etag), calls.get(2).json());
    }
  }

  @Test
  void markdownUploadReportsMissingOrInvalidEtagAtComplete() throws Exception {
    var tag = new AtomicReference<String>();
    try (var mock =
        new Mock(
            (request, exchange) -> {
              switch (request.path()) {
                case "/v2/media-images/prepare" ->
                    json(
                        exchange,
                        200,
                        Map.of(
                            "upload_id",
                            "image-upload",
                            "upload_url",
                            base(exchange) + "/image",
                            "expires_in",
                            120));
                case "/image" -> {
                  if (!tag.get().isEmpty()) exchange.getResponseHeaders().add("ETag", tag.get());
                  exchange.sendResponseHeaders(200, -1);
                }
                default -> throw new AssertionError(request.path());
              }
            })) {
      for (String etag : List.of("", "W/\"not-md5\"", "0123456789abcdef0123456789abcdef")) {
        tag.set(etag);
        var failure =
            platformFailure(
                direct(mock, BOT).uploadMarkdownImage("image.png", "image/png", new byte[] {1}));
        assertEquals("MEDIA_ETAG_INVALID", failure.code());
        assertTrue(failure.getMessage().contains("Markdown image complete"));
        assertTrue(failure.getMessage().contains("image-upload"));
      }
      assertEquals(3, mock.requests(r -> r.path().equals("/image")).size());
      assertTrue(mock.requests(r -> r.path().endsWith("/complete")).isEmpty());
    }
  }

  @Test
  void markdownUploadRejectsTheExpiredPresignedUrlBeforePut() throws Exception {
    try (var mock =
        new Mock(
            (request, exchange) -> {
              assertEquals("/v2/media-images/prepare", request.path());
              Thread.sleep(1100);
              json(
                  exchange,
                  200,
                  Map.of(
                      "upload_id",
                      "upload",
                      "upload_url",
                      base(exchange) + "/image",
                      "expires_in",
                      1));
            })) {
      assertEquals(
          "MEDIA_UPLOAD_EXPIRED",
          platformFailure(
                  direct(mock, BOT).uploadMarkdownImage("image.png", "image/png", new byte[] {1}))
              .code());
      assertEquals(1, mock.requests(r -> !r.path().startsWith("/app/")).size());
    }
  }

  @Test
  void voiceUploadSupportsGroupBase64AndC2cUrlWithoutSendingAMessage() throws Exception {
    try (var mock =
        new Mock(
            (request, exchange) ->
                json(exchange, 200, Map.of("file_info", "media-info", "ttl", 3600)))) {
      PlatformApi api = direct(mock, BOT);
      var group = new ChatRef(BOT, Scene.GROUP, "group", "");
      var user = new ChatRef(BOT, Scene.C2C, "user", "");
      byte[] voice = new byte[5_000_000];
      voice[voice.length - 1] = 1;
      assertEquals(
          new MediaUploadResult("media-info", 3600, group),
          await(api.uploadVoice(group, "voice.wav", voice)));
      var url = URI.create("https://example.test/voice.wav");
      assertEquals(
          new MediaUploadResult("media-info", 3600, user), await(api.uploadVoice(user, url)));
      var calls = mock.requests(r -> !r.path().startsWith("/app/"));
      assertEquals(
          List.of("/v2/groups/group/files", "/v2/users/user/files"),
          calls.stream().map(Request::path).toList());
      var groupBody = calls.get(0).json();
      assertEquals(Set.of("file_type", "srv_send_msg", "file_data"), groupBody.keySet());
      assertEquals(3, groupBody.get("file_type"));
      assertEquals(false, groupBody.get("srv_send_msg"));
      assertArrayEquals(voice, Base64.getDecoder().decode((String) groupBody.get("file_data")));
      assertEquals(
          Map.of("file_type", 3, "url", url.toString(), "srv_send_msg", false),
          calls.get(1).json());
    }
  }

  @Test
  void largeGroupVoiceUploadsEachChunkFinishesEachPartAndMerges() throws Exception {
    int block = 6_000_000;
    byte[] bytes = new byte[10_002_435];
    bytes[0] = 1;
    bytes[block] = 2;
    bytes[bytes.length - 1] = 3;
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  switch (request.path()) {
                    case "/v2/groups/group/upload_prepare" ->
                        json(
                            exchange,
                            200,
                            Map.of(
                                "upload_id",
                                "large",
                                "block_size",
                                String.valueOf(block),
                                "parts",
                                List.of(
                                    Map.of(
                                        "part_index", 2, "upload_url", base(exchange) + "/part2"),
                                    Map.of(
                                        "index", 1, "presigned_url", base(exchange) + "/part1"))));
                    case "/part1", "/part2" -> exchange.sendResponseHeaders(200, -1);
                    case "/v2/groups/group/upload_part_finish" -> json(exchange, 200, Map.of());
                    case "/v2/groups/group/files" ->
                        json(exchange, 200, Map.of("file_info", "merged", "ttl", "1800"));
                    default -> throw new AssertionError(request.path());
                  }
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var group = new ChatRef(BOT, Scene.GROUP, "group", "");
      assertEquals(
          new MediaUploadResult("merged", 1800, group),
          await(queue.owned("plugin", BOT).uploadVoice(group, "voice.wav", bytes)));
      var calls = mock.requests(r -> !r.path().startsWith("/app/"));
      assertEquals(
          List.of(
              "/v2/groups/group/upload_prepare",
              "/part1",
              "/v2/groups/group/upload_part_finish",
              "/part2",
              "/v2/groups/group/upload_part_finish",
              "/v2/groups/group/files"),
          calls.stream().map(Request::path).toList());
      assertEquals(
          Map.of(
              "file_type",
              3,
              "file_size",
              String.valueOf(bytes.length),
              "file_name",
              "voice.wav",
              "md5",
              hash("MD5", bytes),
              "sha1",
              hash("SHA-1", bytes),
              "md5_10m",
              hash("MD5", Arrays.copyOf(bytes, 10_002_432))),
          calls.get(0).json());
      for (int i = 0; i < 2; i++) {
        byte[] chunk =
            Arrays.copyOfRange(bytes, i * block, Math.min((i + 1) * block, bytes.length));
        var put = calls.get(i * 2 + 1);
        assertEquals("PUT", put.method());
        assertAnonymous(put);
        assertArrayEquals(chunk, put.bytes());
        assertEquals(
            Map.of(
                "upload_id",
                "large",
                "part_index",
                i + 1,
                "block_size",
                String.valueOf(chunk.length),
                "md5",
                hash("MD5", chunk)),
            calls.get(i * 2 + 2).json());
      }
      assertEquals(
          Map.of("file_type", 3, "srv_send_msg", false, "upload_id", "large"),
          calls.getLast().json());
    }
  }

  @Test
  void multipartUsesPerPartSizesAndValidatesEveryPartBeforeAnyPut() throws Exception {
    byte[] bytes = new byte[12 * 1024 * 1024 + 1];
    bytes[0] = 1;
    bytes[4 * 1024 * 1024] = 2;
    var sizes = new AtomicReference<>(List.of(4 * 1024 * 1024, 8 * 1024 * 1024 + 1));
    try (var mock =
            new Mock(
                (request, exchange) -> {
                  switch (request.path()) {
                    case "/v2/groups/group/upload_prepare" -> {
                      var lengths = sizes.get();
                      json(
                          exchange,
                          200,
                          Map.of(
                              "upload_id",
                              "variable",
                              "block_size",
                              7 * 1024 * 1024,
                              "parts",
                              List.of(
                                  Map.of(
                                      "part_index",
                                      1,
                                      "block_size",
                                      lengths.getFirst(),
                                      "upload_url",
                                      base(exchange) + "/part1"),
                                  Map.of(
                                      "part_index",
                                      2,
                                      "block_size",
                                      lengths.getLast(),
                                      "upload_url",
                                      base(exchange) + "/part2"))));
                    }
                    case "/part1", "/part2" -> exchange.sendResponseHeaders(200, -1);
                    case "/v2/groups/group/upload_part_finish" -> json(exchange, 200, Map.of());
                    case "/v2/groups/group/files" ->
                        json(exchange, 200, Map.of("file_info", "ok", "ttl", 60));
                    default -> throw new AssertionError(request.path());
                  }
                });
        var db = database();
        var queue = queue(mock, db, BOT)) {
      var api = queue.owned("plugin", BOT);
      var group = new ChatRef(BOT, Scene.GROUP, "group", "");
      for (var invalid :
          List.of(
              List.of(
                  1,
                  12 * 1024 * 1024), // Exact coverage, but the second queued part exceeds 16 MiB.
              List.of(1, bytes.length), // The last part extends past the file.
              List.of(1, 1))) { // The descriptors do not cover the file.
        sizes.set(invalid);
        var failure = platformFailure(api.uploadVoice(group, "voice.wav", bytes));
        assertTrue(failure.getMessage().contains("upload_prepare"));
        assertTrue(failure.getMessage().contains("upload_id=variable"));
        if (invalid.getLast() == 12 * 1024 * 1024)
          assertTrue(failure.getMessage().contains("16 MiB"));
        assertTrue(mock.requests(r -> r.method().equals("PUT")).isEmpty());
      }
      sizes.set(List.of(4 * 1024 * 1024, 8 * 1024 * 1024 + 1));
      assertEquals("ok", await(api.uploadVoice(group, "voice.wav", bytes)).fileInfo());
      var chunks = mock.requests(r -> r.method().equals("PUT"));
      assertEquals(sizes.get(), chunks.stream().map(r -> r.bytes().length).toList());
      assertEquals(1, chunks.getFirst().bytes()[0]);
      assertEquals(2, chunks.getLast().bytes()[0]);
    }
  }

  private static NoticeEvent interaction(BotId bot, String inner) {
    return (NoticeEvent)
        new QqEventCodec()
            .normalize(
                bot,
                envelope(
                    "INTERACTION_CREATE",
                    OUTER,
                    Map.of("id", inner, "group_openid", "chat", "chat_type", 1)));
  }

  private static Map<String, Object> envelope(String type, String outer, Map<String, Object> raw) {
    return Map.of("op", 0, "t", type, "id", outer, "d", raw);
  }

  private static NoticeEvent notice(
      BotId bot, Scene scene, String type, String outer, Instant time) {
    var raw = new LinkedHashMap<String, Object>();
    raw.put("id", INNER);
    raw.put("timestamp", time.toString());
    raw.put(
        switch (scene) {
          case GROUP -> "group_openid";
          case C2C -> "user_openid";
          default -> "channel_id";
        },
        "chat");
    if (type.equals("INTERACTION_CREATE"))
      raw.put(
          "chat_type",
          switch (scene) {
            case GROUP -> 1;
            case C2C -> 2;
            default -> 0;
          });
    return (NoticeEvent) new QqEventCodec().normalize(bot, envelope(type, outer, raw));
  }

  private JdbcDatabase database() {
    return new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve("queue.db"), "", "");
  }

  private AstraRuntime runtime(URI base) {
    var props =
        Map.of(
            "astra.database.url",
            "jdbc:sqlite:" + temp.resolve("runtime.db"),
            "astra.redis.enabled",
            false,
            "astra.lock-file",
            temp.resolve("runtime.lock").toString(),
            "astra.plugins.directory",
            temp.resolve("plugins").toString(),
            "astra.bots[0].app-id",
            BOT.appId(),
            "astra.bots[0].secret",
            "secret",
            "astra.bots[0].api-base",
            base.toString());
    var config =
        new Binder(new MapConfigurationPropertySource(props))
            .bind("astra", Bindable.of(AstraConfig.class))
            .get();
    return new AstraRuntime(config);
  }

  private static OutboundQueue queue(Mock mock, JdbcDatabase db, BotId... bots) {
    var apis = new HashMap<BotId, DirectQqApi>();
    for (var bot : bots) apis.put(bot, direct(mock, bot));
    var policies = Arrays.stream(bots).map(bot -> new BotPolicy(bot, 4, 32, "", false)).toList();
    return new OutboundQueue(
        new MemoryEventQueue(policies),
        new JdbcOutboundStore(db),
        apis,
        (job, response, error) -> {});
  }

  private static DirectQqApi direct(Mock mock, BotId bot) {
    return new DirectQqApi(
        new BotCredentials(bot, "secret", mock.base(), Duration.ofSeconds(8)), new RouteCatalog());
  }

  private static void assertAnonymous(Request request) {
    assertNull(request.headers().getFirst("Authorization"));
    assertTrue(
        request.headers().values().stream()
            .flatMap(Collection::stream)
            .noneMatch(value -> value.contains(TOKEN) || value.contains("QQBot")));
  }

  private static <T> T await(CompletionStage<T> stage) throws Exception {
    return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
  }

  private static Throwable failure(CompletionStage<?> stage) {
    return assertThrows(ExecutionException.class, () -> await(stage)).getCause();
  }

  private static PlatformException platformFailure(CompletionStage<?> stage) {
    return assertInstanceOf(PlatformException.class, failure(stage));
  }

  private static String hash(String algorithm, byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
  }

  private static URI base(HttpExchange exchange) {
    return URI.create("http://127.0.0.1:" + exchange.getLocalAddress().getPort());
  }

  private static void json(HttpExchange exchange, int status, Map<String, Object> data)
      throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    binary(exchange, status, QqJson.write(data).getBytes(StandardCharsets.UTF_8));
  }

  private static void binary(HttpExchange exchange, int status, byte[] bytes) throws IOException {
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  private record Request(String method, String path, Headers headers, byte[] bytes) {
    Map<String, Object> json() {
      return QqJson.map(new String(bytes, StandardCharsets.UTF_8));
    }
  }

  @FunctionalInterface
  private interface Handler {
    void handle(Request request, HttpExchange exchange) throws Exception;
  }

  private static final class Mock implements AutoCloseable {
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    Mock(Handler handler) throws IOException {
      this(
          handler,
          (request, exchange) ->
              json(exchange, 200, Map.of("access_token", TOKEN, "expires_in", 7200)));
    }

    Mock(Handler handler, Handler tokenHandler) throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(executor);
      server.createContext(
          "/",
          exchange -> {
            try (exchange) {
              var request =
                  new Request(
                      exchange.getRequestMethod(),
                      exchange.getRequestURI().getPath(),
                      exchange.getRequestHeaders(),
                      exchange.getRequestBody().readAllBytes());
              requests.add(request);
              if (request.path().equals("/app/getAppAccessToken"))
                tokenHandler.handle(request, exchange);
              else if (request.path().equals("/warm-token")) json(exchange, 200, Map.of());
              else handler.handle(request, exchange);
            } catch (Throwable failure) {
              failures.add(failure);
            }
          });
      server.start();
    }

    URI base() {
      return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    List<Request> requests(Predicate<Request> filter) {
      return requests.stream().filter(filter).toList();
    }

    @Override
    public void close() {
      server.stop(0);
      executor.close();
      assertTrue(failures.isEmpty(), failures::toString);
    }
  }
}
