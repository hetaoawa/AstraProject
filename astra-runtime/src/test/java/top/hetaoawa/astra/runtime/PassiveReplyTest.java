package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

class PassiveReplyTest {
  @TempDir Path temp;
  private final BotId bot = new BotId("bot", "production");

  @Test
  void versionFiveExtendsStoredGroupDeadlinesOnceWithoutReplenishingCounts() {
    String url = "jdbc:sqlite:" + temp.resolve("upgrade-v5.db");
    long now = System.currentTimeMillis();
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      db.jdbc.execute("DROP TABLE astra_group_reply_policy");
      db.jdbc.execute("ALTER TABLE astra_reply_contexts DROP COLUMN sender_user_openid");
      db.jdbc.execute("ALTER TABLE astra_reply_contexts DROP COLUMN sender_union_openid");
      db.jdbc.update("UPDATE astra_schema_version SET version=5");
      var store = new JdbcOutboundStore(db);
      store.rememberReply("group", "g", now + 300_000, 5);
      store.rememberReply("private", "p", now + 3_600_000, 4);
      assertEquals(1, store.claimReply("group", "g", now).sequence());
    }
    for (int index = 0; index < 2; index++) {
      try (var db = new JdbcDatabase("sqlite", url, "", "")) {
        var store = new JdbcOutboundStore(db);
        var group = store.claimReply("group", "g", now + 600_000);
        assertEquals(2 + index, group.sequence());
        assertEquals(now + 3_600_000, group.expiresAt());
        assertEquals(now + 3_600_000, store.claimReply("private", "p", now).expiresAt());
      }
    }
  }

  @Test
  void automaticGroupReuseFollowsLatestEventModeAndDirectRepliesStillWork() throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests);
    try (var db = database("mode");
        var queue = queue(db, server, "")) {
      var messaging = new QqMessaging("plugin", bot, queue);
      var at = message("GROUP_AT_MESSAGE_CREATE", "at", Instant.now().minusSeconds(4), "");
      queue.observe(at);
      await(messaging.send(at.chat(), MessagePayload.text("active")));
      assertFalse(requests.getLast().containsKey("msg_id"));
      await(messaging.reply(at, MessagePayload.text("direct")));
      assertEquals(1, requests.getLast().get("msg_seq"));
      var full = message("GROUP_MESSAGE_CREATE", "full", Instant.now().minusSeconds(3), "");
      queue.observe(full);
      queue.observe(at);
      await(messaging.send(at.chat(), MessagePayload.text("borrowed")));
      assertEquals("full", requests.getLast().get("msg_id"));
      assertEquals(1, requests.getLast().get("msg_seq"));
      queue.observe(message("GROUP_AT_MESSAGE_CREATE", "at-new", Instant.now(), ""));
      queue.observe(full);
      await(messaging.send(at.chat(), MessagePayload.text("active")));
      assertFalse(requests.getLast().containsKey("msg_id"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void groupAndPrivateRepliesSpendOneCounterAndRejectOtherTargets() throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests);
    try (var db = database("group-private");
        var queue = queue(db, server, "")) {
      var messaging = new QqMessaging("plugin", bot, queue);
      var group =
          group(
              "source",
              Instant.now().minusSeconds(600),
              Map.of("member_openid", "member", "user_openid", "user"));
      queue.observe(group);
      var text = MessagePayload.text("reply");
      assertThrows(
          ExecutionException.class,
          () -> await(messaging.replyPrivately(group, "other-user", text)));
      var lowLevel = queue.owned("plugin", bot);
      var explicit = Map.<String, Object>of("msg_id", "source", "msg_seq", 1);
      assertThrows(
          ExecutionException.class,
          () -> await(lowLevel.raw("POST", "/v2/groups/wrong-group/messages", Map.of(), explicit)));
      assertThrows(
          ExecutionException.class,
          () -> await(lowLevel.raw("POST", "/v2/users/other-user/messages", Map.of(), explicit)));
      assertTrue(requests.isEmpty());
      await(lowLevel.raw("POST", "/v2/groups/group/messages", Map.of(), explicit));
      assertThrows(
          ExecutionException.class,
          () -> await(lowLevel.raw("POST", "/v2/groups/group/messages", Map.of(), explicit)));
      var replies = new ArrayList<CompletableFuture<ApiResponse>>();
      for (int i = 0; i < 4; i++) {
        var future =
            i % 2 == 0
                ? messaging.reply(group, text)
                : messaging.replyPrivately(group, "user", text);
        replies.add(future.toCompletableFuture());
      }
      await(
          CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).thenApply(ok -> null));
      assertEquals(5, requests.size());
      assertEquals(
          Set.of(1, 2, 3, 4, 5),
          requests.stream()
              .map(body -> (Integer) body.get("msg_seq"))
              .collect(java.util.stream.Collectors.toSet()));
      assertEquals(
          2,
          requests.stream()
              .filter(body -> "/v2/users/user/messages".equals(body.get("_path")))
              .count());
      assertThrows(ExecutionException.class, () -> await(messaging.reply(group, text)));
      assertThrows(
          ExecutionException.class, () -> await(messaging.replyPrivately(group, "user", text)));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void privateGroupReplyAcceptsOnlyMatchingSameBotUnionWhenUserOpenidIsAbsent() throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests);
    try (var db = database("union-sender");
        var queue =
            queue(
                db,
                server,
                "",
                (user, union) ->
                    user.equals(new Identity(bot, EntityType.USER, "user_openid", "recipient"))
                        && "same-person".equals(union))) {
      var messaging = new QqMessaging("plugin", bot, queue);
      var source =
          group(
              "union-source",
              Instant.now(),
              Map.of("member_openid", "member", "union_openid", "same-person"));
      queue.observe(source);
      assertThrows(
          ExecutionException.class,
          () -> await(messaging.replyPrivately(source, "different", MessagePayload.text("reply"))));
      var suggested = MessagePayload.text("reply").withSuggestionTexts(List.of("next"));
      var invalid = assertThrows(ExecutionException.class, () -> await(messaging.reply(source, suggested)));
      assertInstanceOf(IllegalArgumentException.class, invalid.getCause());
      await(messaging.replyPrivately(source, "recipient", suggested));
      assertEquals(List.of(Map.of("text", "next")), requests.getFirst().get("suggest_prompt"));
      assertEquals(1, requests.size());
      assertEquals("/v2/users/recipient/messages", requests.getFirst().get("_path"));
      assertEquals(1, requests.getFirst().get("msg_seq"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void groupRoleDowngradeRechecksQueuedClaimsAndRequiresNewEvidenceToRearm() {
    try (var db = database("role")) {
      var store = new JdbcOutboundStore(db);
      long now = System.currentTimeMillis();
      String chat = new ChatRef(bot, Scene.GROUP, "group", "").key();
      var group = new OutboundStore.GroupReply(chat, "admin", false);
      store.observeGroupReply(chat, "orig", now - 1000, now + 3_599_000, true, "admin", true, null);
      for (int i = 1; i <= 5; i++)
        assertEquals(i, store.claimGroupReply(group, "orig", now, null).sequence());
      var sixth = store.claimGroupReply(group, "orig", now, null);
      store.reserve("sixth", bot.key(), "plugin");
      store.observeGroupReply(
          chat, "member-event", now, now + 3_600_000, true, "admin", false, null);
      assertThrows(
          PlatformException.class, () -> store.startGroupReply("sixth", group, sixth, now));
      assertNull(store.claimGroupReply(group, "orig", now, null));
      store.observeGroupReply(
          chat, "new-admin-event", now + 1, now + 3_600_001, true, "admin", true, null);
      for (int i = 7; i <= 50; i++)
        assertEquals(i, store.claimGroupReply(group, "orig", now + 1, null).sequence());
      assertNull(store.claimGroupReply(group, "orig", now + 1, null));
      var noAdmin = new OutboundStore.GroupReply(chat, "", false);
      for (int i = 1; i <= 5; i++)
        assertEquals(i, store.claimGroupReply(noAdmin, "member-event", now + 1, null).sequence());
      assertNull(store.claimGroupReply(noAdmin, "member-event", now + 1, null));
    }
  }

  @Test
  void platformQuotaErrorsAcrossGroupAndPrivateRepliesDowngradeAndFreshRoleCanRearm()
      throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests);
    try (var db = database("feedback");
        var queue = queue(db, server, "admin")) {
      var messaging = new QqMessaging("plugin", bot, queue);
      var original =
          group(
              "id",
              Instant.now().minusSeconds(2),
              Map.of("member_openid", "admin", "member_role", "owner", "user_openid", "user"));
      queue.observe(original);
      var text = MessagePayload.text("reply");
      var rejection = MessagePayload.text("platform quota rejection");
      for (int sequence = 1; sequence <= 6; sequence++) await(messaging.reply(original, text));
      assertThrows(ExecutionException.class, () -> await(messaging.reply(original, rejection)));
      await(messaging.reply(original, text)); // A platform success breaks the rejection streak.
      for (int i = 0; i < 3; i++) {
        var reply =
            i % 2 == 0
                ? messaging.replyPrivately(original, "user", rejection)
                : messaging.reply(original, rejection);
        var failure = assertThrows(ExecutionException.class, () -> await(reply));
        assertEquals(
            "40034128", assertInstanceOf(PlatformException.class, failure.getCause()).code());
      }
      queue.observe(original);
      assertThrows(ExecutionException.class, () -> await(messaging.reply(original, text)));
      assertEquals(11, requests.size());
      queue.observe(
          group(
              "new-owner",
              Instant.now(),
              Map.of("member_openid", "admin", "member_role", "admin")));
      await(messaging.replyPrivately(original, "user", text));
      assertEquals(12, requests.getLast().get("msg_seq"));
    } finally {
      server.stop(0);
    }
  }

  private OutboundQueue queue(JdbcDatabase db, HttpServer server, String admin) {
    return queue(db, server, admin, (user, union) -> false);
  }

  private OutboundQueue queue(
      JdbcDatabase db,
      HttpServer server,
      String admin,
      java.util.function.BiPredicate<Identity, String> matchesUnion) {
    var routes = new RouteCatalog();
    var api =
        new DirectQqApi(
            new BotCredentials(
                bot,
                "secret",
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Duration.ofSeconds(3)),
            routes,
            new OutboundLimits(
                bot, routes, OutboundLimits.Policy.defaults(), new JdbcQuotaStore(db)));
    return new OutboundQueue(
        new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 100, "", false))),
        new JdbcOutboundStore(db),
        Map.of(bot, api),
        (job, response, error) -> {},
        Map.of(bot, admin),
        matchesUnion);
  }

  private MessageEvent group(String id, Instant at, Map<String, Object> author) {
    return (MessageEvent)
        new QqEventCodec()
            .normalize(
                bot,
                Map.of(
                    "t",
                    "GROUP_MESSAGE_CREATE",
                    "d",
                    Map.of(
                        "id",
                        id,
                        "group_openid",
                        "group",
                        "timestamp",
                        at.toString(),
                        "author",
                        author)));
  }

  @Test
  void versionFourUpgradePreservesExistingDataAndCanBeReopened() {
    String url = "jdbc:sqlite:" + temp.resolve("upgrade.db");
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      db.jdbc.execute("DROP TABLE astra_reply_contexts");
      db.jdbc.update("UPDATE astra_schema_version SET version=4");
      db.jdbc.update(
          "INSERT INTO astra_plugin_state(plugin_id,bot_key,enabled_flag)"
              + " VALUES('plugin','bot',1)");
    }
    for (int i = 0; i < 2; i++) {
      try (var db = new JdbcDatabase("sqlite", url, "", "")) {
        assertEquals(
            9, db.jdbc.queryForObject("SELECT version FROM astra_schema_version", Integer.class));
        assertEquals(
            1,
            db.jdbc.queryForObject(
                "SELECT enabled_flag FROM astra_plugin_state WHERE plugin_id='plugin'",
                Integer.class));
        var store = new JdbcOutboundStore(db);
        store.rememberReply("chat", "id", System.currentTimeMillis() + 300_000, 5);
        assertEquals(i + 1, store.claimReply("chat", "id", System.currentTimeMillis()).sequence());
      }
    }
  }

  @Test
  void contextsSurviveRestartAndDuplicateObservationsNeverReplenishOrExtendThem() {
    String url = "jdbc:sqlite:" + temp.resolve("restart.db");
    String chat = new ChatRef(bot, Scene.GROUP, "group", "").key();
    long now = System.currentTimeMillis(), expiry = now + 300_000;
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      var store = new JdbcOutboundStore(db);
      store.rememberReply(chat, "message", expiry, 5);
      assertEquals(1, store.claimReply(chat, "message", now).sequence());
      store.rememberReply(chat, "message", expiry + 100_000, 50);
      assertEquals(expiry, store.claimReply(chat, null, now).expiresAt());
      assertEquals(
          1, db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_reply_contexts", Integer.class));
    }
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      var store = new JdbcOutboundStore(db);
      for (int i = 3; i <= 5; i++) assertEquals(i, store.claimReply(chat, null, now).sequence());
      assertNull(store.claimReply(chat, null, now));
      store.rememberReply(chat, "message", expiry, 5);
      assertNull(store.claimReply(chat, "message", now));
      store.rememberReply(chat, "boundary", expiry, 5);
      assertNull(store.claimReply(chat, "boundary", expiry));
      store.cleanup(0);
    }
  }

  @Test
  void concurrentPluginsShareOneCounterAndRelationsRemainIsolated() throws Exception {
    try (var db = database("concurrency")) {
      var store = new JdbcOutboundStore(db);
      var group = new ChatRef(bot, Scene.GROUP, "same", "");
      var c2c = new ChatRef(bot, Scene.C2C, "same", "");
      var otherBot = new ChatRef(new BotId("other", "production"), Scene.GROUP, "same", "");
      var sandbox = new ChatRef(new BotId("bot", "sandbox"), Scene.GROUP, "same", "");
      long now = System.currentTimeMillis();
      for (var chat : List.of(group, c2c, otherBot, sandbox))
        store.rememberReply(
            chat.key(), "same-id", now + 300_000, chat.scene() == Scene.C2C ? 4 : 5);
      try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
        var calls = new ArrayList<Future<OutboundStore.Reply>>();
        for (int i = 0; i < 30; i++)
          calls.add(workers.submit(() -> store.claimReply(group.key(), null, now)));
        var sequences = new HashSet<Integer>();
        int granted = 0;
        for (var call : calls) {
          var reply = call.get(5, TimeUnit.SECONDS);
          if (reply != null) {
            granted++;
            sequences.add(reply.sequence());
          }
        }
        assertEquals(5, granted);
        assertEquals(Set.of(1, 2, 3, 4, 5), sequences);
      }
      for (int i = 1; i <= 4; i++)
        assertEquals(i, store.claimReply(c2c.key(), null, now).sequence());
      assertNull(store.claimReply(c2c.key(), null, now));
      assertEquals(1, store.claimReply(otherBot.key(), null, now).sequence());
      assertEquals(1, store.claimReply(sandbox.key(), null, now).sequence());
      assertNull(store.claimReply(new ChatRef(bot, Scene.GROUP, "different", "").key(), null, now));
    }
  }

  @Test
  void explicitAndAutomaticMessagesShareIdsAndOnlyExhaustedPoolsUseActiveSending()
      throws Exception {
    List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
    var server = server(requests);
    try (var db = database("messages")) {
      var store = new JdbcOutboundStore(db);
      var routes = new RouteCatalog();
      var limits =
          new OutboundLimits(bot, routes, OutboundLimits.Policy.defaults(), new JdbcQuotaStore(db));
      var api =
          new DirectQqApi(
              new BotCredentials(
                  bot,
                  "secret",
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                  Duration.ofSeconds(3)),
              routes,
              limits);
      var backend = new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 100, "", false)));
      try (var queue =
          new OutboundQueue(backend, store, Map.of(bot, api), (job, response, failure) -> {})) {
        var first =
            message("GROUP_MESSAGE_CREATE", "first", Instant.now().minusSeconds(2), "index1");
        var second = message("GROUP_MESSAGE_CREATE", "second", Instant.now(), "index2");
        queue.observe(first);
        queue.observe(second);
        var a = new QqMessaging("a", bot, queue);
        var b = new QqMessaging("b", bot, queue);
        await(a.reply(second, Map.of("content", "explicit", "is_wakeup", true)));
        assertEquals("second", requests.getLast().get("msg_id"));
        assertFalse(requests.getLast().containsKey("is_wakeup"));
        // Re-delivery with a different event index must still spend the same message ID's budget.
        queue.observe(
            message("GROUP_MESSAGE_CREATE", "first", first.data().occurredAt(), "other-index"));
        for (int i = 2; i <= 5; i++) {
          await(a.send(first.chat(), MessagePayload.text("automatic")));
          assertEquals("second", requests.getLast().get("msg_id"));
          assertEquals(i, requests.getLast().get("msg_seq"));
        }
        for (int i = 1; i <= 5; i++) {
          await(b.send(first.chat(), MessagePayload.text("automatic")));
          assertEquals("first", requests.getLast().get("msg_id"));
          assertEquals(i, requests.getLast().get("msg_seq"));
        }
        assertThrows(
            ExecutionException.class,
            () -> a.reply(first, MessagePayload.text("exhausted")).toCompletableFuture().get());
        assertEquals(10, requests.size());
        await(a.send(first.chat(), MessagePayload.text("active")));
        assertFalse(requests.getLast().containsKey("msg_id"));
        var expired =
            message("GROUP_MESSAGE_CREATE", "expired", Instant.now().minusSeconds(3600), "");
        queue.observe(expired);
        assertThrows(
            ExecutionException.class,
            () -> a.reply(expired, MessagePayload.text("expired")).toCompletableFuture().get());
        await(a.send(expired.chat(), MessagePayload.text("active")));
        assertFalse(requests.getLast().containsKey("msg_id"));

        var privateMessage =
            message("C2C_MESSAGE_CREATE", "private", Instant.now().minusSeconds(600), "");
        queue.observe(privateMessage);
        for (int i = 1; i <= 4; i++) {
          await(a.send(privateMessage.chat(), MessagePayload.text("private")));
          assertEquals("private", requests.getLast().get("msg_id"));
          assertEquals(i, requests.getLast().get("msg_seq"));
        }
        await(b.send(privateMessage.chat(), MessagePayload.text("active")));
        assertFalse(requests.getLast().containsKey("msg_id"));
      }
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "C2C_MESSAGE_CREATE,true,false",
    "GROUP_MESSAGE_CREATE,false,false",
    "GROUP_MESSAGE_CREATE,false,true"
  })
  void queuedAutomaticSendRecoversFromExpiryOrModeChange(
      String eventType, boolean addReplacement, boolean switchToAt) throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var blocked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var server =
        server(
            requests,
            request -> {
              if ("block".equals(request.get("content"))) {
                blocked.countDown();
                try {
                  assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(e);
                }
              }
              return 0;
            });
    try (var db = database("queued-expiry");
        var queue = queue(db, server, "")) {
      var messaging = new QqMessaging("plugin", bot, queue);
      var messageTime = Instant.now();
      var chat = message(eventType, "initial", messageTime, "").chat();
      var preceding = messaging.send(chat, MessagePayload.text("block"));
      try {
        assertTrue(blocked.await(5, TimeUnit.SECONDS));
        var deadline = switchToAt ? Instant.now().plusSeconds(60) : Instant.now().plusMillis(1200);
        var expiring = message(eventType, "expiring", deadline.minusSeconds(3600), "");
        queue.observe(expiring);
        String text = switchToAt ? "recover <qqbot-at-everyone/>" : "recover";
        var automatic = messaging.send(chat, MessagePayload.text(text));
        var explicit = messaging.reply(expiring, MessagePayload.text("explicit"));
        assertEquals(
            2,
            db.jdbc.queryForObject(
                "SELECT next_seq FROM astra_reply_contexts WHERE message_id='expiring'",
                Integer.class));
        if (addReplacement) {
          var now = Instant.now();
          queue.observe(message(eventType, "newest", now, ""));
          queue.observe(message(eventType, "older", now.minusSeconds(5), ""));
        }
        if (switchToAt) queue.observe(message("GROUP_AT_MESSAGE_CREATE", "at", Instant.now(), ""));
        else while (Instant.now().isBefore(deadline)) Thread.sleep(10);
        release.countDown();
        await(preceding);
        await(automatic);
        if (switchToAt) {
          await(explicit);
          assertEquals(3, requests.size());
          assertEquals("expiring", requests.getLast().get("msg_id"));
        } else {
          var failure = assertThrows(ExecutionException.class, () -> await(explicit));
          assertEquals(
              "REPLY_EXPIRED",
              assertInstanceOf(PlatformException.class, failure.getCause()).code());
          assertEquals(2, requests.size());
        }
        var sent = requests.get(1);
        assertEquals(text, sent.get("content"));
        if (addReplacement) {
          assertEquals("newest", sent.get("msg_id"));
          assertEquals(1, sent.get("msg_seq"));
        } else {
          assertFalse(sent.containsKey("msg_id"));
          assertFalse(sent.containsKey("msg_seq"));
        }
      } finally {
        release.countDown();
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void storedGroupJobsFromBeforeTheRetryChangeKeepTheirAutomaticReplyFlag() throws Exception {
    var chat = new ChatRef(bot, Scene.GROUP, "group", "");
    var job =
        new OutboundQueue.Job(
            "queued",
            bot,
            "plugin",
            "POST",
            "/v2/groups/group/messages",
            Map.of(),
            Map.of("msg_id", "source", "msg_seq", 1),
            null,
            null,
            Map.of(),
            Map.of(),
            System.currentTimeMillis() + 60_000,
            true,
            chat,
            true);
    String oldPayload =
        QqJson.write(job)
            .replace("\"replySource\"", "\"groupReplySource\"")
            .replace("\"automaticReply\"", "\"automaticGroupReply\"");
    var restored = QqJson.MAPPER.readValue(oldPayload, OutboundQueue.Job.class);
    assertEquals(job, restored);
  }

  @Test
  void automaticSendTriesOtherIdsAndThenActiveWhenQqRejectsTheReply() throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var after = new AtomicInteger();
    var server = server(requests, request -> switch (request.get("content").toString()) {
      case "explicit expired" -> 40034005;
      case "explicit quota" -> 40034128;
      case "try older" -> "newest".equals(request.get("msg_id")) ? 40034005
          : requests.size() == 4 ? 50000001 : 0;
      default -> request.containsKey("msg_id") ? 40034128 : 0;
    });
    try (var db = database("qq-rejected");
        var queue = guardedQueue(db, server, null, (job, result, failure) -> after.incrementAndGet())) {
      var now = Instant.now();
      var newest = message("GROUP_MESSAGE_CREATE", "newest", now, "");
      queue.observe(message("GROUP_MESSAGE_CREATE", "older", now.minusSeconds(5), ""));
      queue.observe(newest);
      var messaging = new QqMessaging("plugin", bot, queue);
      for (String text : List.of("explicit expired", "explicit quota")) {
        var failure = assertThrows(ExecutionException.class,
            () -> await(messaging.reply(newest, MessagePayload.text(text))));
        assertEquals(text.endsWith("expired") ? "40034005" : "40034128",
            assertInstanceOf(PlatformException.class, failure.getCause()).code());
      }
      assertEquals(2, requests.size());
      await(messaging.send(newest.chat(), MessagePayload.text("try older")));
      assertEquals(3, after.get());
      assertEquals("newest", requests.get(2).get("msg_id"));
      assertEquals("older", requests.get(3).get("msg_id"));
      assertEquals(1, requests.get(3).get("msg_seq"));
      assertEquals(requests.get(3), requests.get(4));
      await(messaging.send(newest.chat(), MessagePayload.text("fallback")));
      assertEquals(4, after.get());
      assertEquals(7, requests.size());
      assertEquals("older", requests.get(5).get("msg_id"));
      assertFalse(requests.getLast().containsKey("msg_id"));
      assertFalse(requests.getLast().containsKey("msg_seq"));
    } finally {
      server.stop(0);
    }
  }

  private OutboundQueue guardedQueue(JdbcDatabase db, HttpServer server, OutboundLimits limits,
      OutboundQueue.Observer observer) {
    var credentials = new BotCredentials(bot, "secret",
        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Duration.ofSeconds(3));
    var api = new DirectQqApi(credentials, new RouteCatalog(), limits);
    return new OutboundQueue(new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 10, "", false))),
        new JdbcOutboundStore(db), Map.of(bot, api), observer);
  }

  @ParameterizedTest
  @CsvSource({"40034105,true", "40054013,false", "40034145,false", "40034146,true",
      "40034101,true", "40054003,true", "40054004,false", "40184001,false", "40181001,false"})
  void rejectedReplyCannotBypassTargetBlock(int code, boolean group) throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    try (var db = database("blocked")) {
      var limits = new OutboundLimits(bot, new RouteCatalog(), OutboundLimits.Policy.defaults(),
          new JdbcQuotaStore(db));
      var observations = new ApiObservations(
          new JdbcDirectory(db, List.of(new BotPolicy(bot, 1, 10, "", false))), new JdbcHistory(db, false));
      var server = server(requests, request -> {
        var other = new OutboundQueue.Job("other", bot, "plugin", "POST", (String) request.get("_path"),
            Map.of(), Map.of(), null, null, Map.of(), Map.of(), 0);
        observations.starting(other);
        observations.after(other, null, new PlatformException("blocked", 400, String.valueOf(code), "", true, null));
        limits.feedback("POST", (String) request.get("_path"), Map.of(), 400, Map.of(),
            Map.of("err_code", code), false);
        return 40034005;
      });
      try (var queue = guardedQueue(db, server, limits, observations)) {
        var source = message(group ? "GROUP_MESSAGE_CREATE" : "C2C_MESSAGE_CREATE", "only", Instant.now(), "");
        queue.observe(source);
        var messaging = new QqMessaging("plugin", bot, queue);
        var error = assertThrows(ExecutionException.class,
            () -> await(messaging.send(source.chat(), MessagePayload.text("blocked"))));
        String expected = switch (code) {
          case 40034105, 40054013 -> "ACTIVE_MESSAGE_DISABLED";
          case 40034145, 40034146 -> "ACTIVE_DAILY_LIMIT";
          default -> "RELATION_UNAVAILABLE";
        };
        assertEquals(expected, assertInstanceOf(PlatformException.class, error.getCause()).code());
        assertEquals(1, requests.size());
        assertEquals("only", requests.getFirst().get("msg_id"));
      } finally {
        server.stop(0);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"true,2", "false,3"})
  void failoverStopsAfterServerUncertaintyOrCandidateLimit(boolean uncertain, int expected) throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests, request -> uncertain && requests.size() == 1 ? 50000001 : 40034005);
    var after = new AtomicInteger();
    try (var db = database("bounded");
        var queue = guardedQueue(db, server, null, (job, result, failure) -> after.incrementAndGet())) {
      var now = Instant.now();
      var source = message("GROUP_MESSAGE_CREATE", "first", now, "");
      for (int i = 1; i <= 4; i++)
        queue.observe(message("GROUP_MESSAGE_CREATE", "id" + i, now.minusSeconds(i), ""));
      queue.observe(source);
      var messaging = new QqMessaging("plugin", bot, queue);
      assertThrows(ExecutionException.class,
          () -> await(messaging.send(source.chat(), MessagePayload.text("bounded"))));
      assertEquals(expected, requests.size());
      assertEquals(uncertain ? 1 : expected, requests.stream().map(r -> r.get("msg_id")).distinct().count());
      assertEquals(1, after.get());
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest
  @CsvSource({"C2C_MESSAGE_CREATE,40034128", "GROUP_MESSAGE_CREATE,40034005"})
  void rejectedContextSurvivesCleanupRestartAndRedelivery(String type, int code) throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests, r -> r.containsKey("msg_id") ? code : 0);
    var source = message(type, "A", Instant.now().minusSeconds(600), "");
    try {
      long expiry;
      try (var db = database("redelivery"); var queue = queue(db, server, "")) {
        queue.observe(source);
        expiry = db.jdbc.queryForObject("SELECT expires_at FROM astra_reply_contexts", Long.class);
        await(new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("first")));
        new JdbcOutboundStore(db).cleanup(0);
      }
      try (var db = database("redelivery"); var queue = queue(db, server, "")) {
        queue.observe(source);
        var store = new JdbcOutboundStore(db);
        assertEquals(expiry, db.jdbc.queryForObject("SELECT expires_at FROM astra_reply_contexts", Long.class));
        assertEquals(1, db.jdbc.queryForObject("SELECT next_seq FROM astra_reply_contexts WHERE rejected=1", Integer.class));
        assertThrows(PlatformException.class, () -> store.checkReply(source.chat().key(), "A", System.currentTimeMillis()));
        await(new QqMessaging("plugin", bot, queue).send(source.chat(), MessagePayload.text("again")));
        assertEquals(3, requests.size());
        assertEquals("A", requests.getFirst().get("msg_id"));
        assertEquals(1, requests.getFirst().get("msg_seq"));
        assertFalse(requests.get(1).containsKey("msg_id"));
        assertFalse(requests.get(2).containsKey("msg_id"));
      }
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest
  @CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void rejectedReplySurvivesRelationLossInEitherOrder(boolean group, boolean lossFirst)
      throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    String type = group ? "GROUP_MESSAGE_CREATE" : "C2C_MESSAGE_CREATE";
    var source = message(type, "A", Instant.now().minusSeconds(600), "");
    var target = group ? new Identity(bot, EntityType.GROUP, "group_openid", "group")
        : new Identity(bot, EntityType.USER, "user_openid", "user");
    var policies = List.of(new BotPolicy(bot, 1, 10, "", false));
    long expiry;
    try (var db = database("relation")) {
      var directory = new JdbcDirectory(db, policies);
      var server = server(requests, request -> {
        if (!request.containsKey("msg_id")) return group ? 40034101 : 40054004;
        if (lossFirst) directory.loseRelation(target);
        return group ? 40034005 : 40034128;
      });
      try (var queue = guardedQueue(db, server, null,
          new ApiObservations(directory, new JdbcHistory(db, false)))) {
        queue.observe(source);
        expiry = db.jdbc.queryForObject("SELECT expires_at FROM astra_reply_contexts", Long.class);
        var messaging = new QqMessaging("plugin", bot, queue);
        var failure = assertThrows(ExecutionException.class,
            () -> await(messaging.send(source.chat(), MessagePayload.text("first"))));
        assertEquals(lossFirst ? "RELATION_UNAVAILABLE" : group ? "40034101" : "40054004",
            assertInstanceOf(PlatformException.class, failure.getCause()).code());
        assertEquals(lossFirst ? 1 : 2, requests.size());
        assertTrue(directory.unavailable(target));
      } finally {
        server.stop(0);
      }
    }
    int before = requests.size();
    assertEquals("A", requests.getFirst().get("msg_id"));
    var server = server(requests);
    try (var db = database("relation")) {
      var directory = new JdbcDirectory(db, policies);
      var observations = new ApiObservations(directory, new JdbcHistory(db, false));
      try (var queue = guardedQueue(db, server, null, observations)) {
        var recovered = new QqEventCodec().normalize(bot, Map.of("t",
            group ? "GROUP_ADD_ROBOT" : "FRIEND_ADD", "d",
            group ? Map.of("group_openid", "group") : Map.of("openid", "user")));
        directory.observe(recovered);
        observations.observe(recovered);
        assertFalse(directory.unavailable(target));
        queue.observe(source);
        assertEquals(expiry, db.jdbc.queryForObject(
            "SELECT expires_at FROM astra_reply_contexts WHERE rejected=1", Long.class));
        var store = new JdbcOutboundStore(db);
        assertNull(store.claimReply(source.chat().key(), "A", System.currentTimeMillis()));
        var messaging = new QqMessaging("plugin", bot, queue);
        await(messaging.send(source.chat(), MessagePayload.text("after recovery")));
        assertFalse(requests.getLast().containsKey("msg_id"));
        queue.observe(message(type, "B", Instant.now(), ""));
        await(messaging.send(source.chat(), MessagePayload.text("fresh")));
        assertEquals(before + 2, requests.size());
        assertEquals("B", requests.getLast().get("msg_id"));
        assertEquals(1, requests.getLast().get("msg_seq"));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void passiveReuseStillWorksAfterActiveDailyBudgetIsSpent() throws Exception {
    var requests = new CopyOnWriteArrayList<Map<String, Object>>();
    var server = server(requests);
    try (var db = database("daily")) {
      var routes = new RouteCatalog();
      var limits =
          new OutboundLimits(bot, routes, OutboundLimits.Policy.defaults(), new JdbcQuotaStore(db));
      var api =
          new DirectQqApi(
              new BotCredentials(
                  bot,
                  "secret",
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                  Duration.ofSeconds(3)),
              routes,
              limits);
      var store = new JdbcOutboundStore(db);
      try (var queue =
          new OutboundQueue(
              new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 10, "", false))),
              store,
              Map.of(bot, api),
              (job, response, failure) -> {})) {
        var source = message("GROUP_MESSAGE_CREATE", "pooled", Instant.now(), "");
        var messaging = new QqMessaging("p", bot, queue);
        await(messaging.send(source.chat(), MessagePayload.text("active")));
        db.jdbc.update(
            "UPDATE astra_quotas SET used_count=1000 WHERE quota_key IN"
                + " (SELECT quota_key FROM astra_quotas WHERE used_count=1)");
        queue.observe(source);
        await(messaging.send(source.chat(), MessagePayload.text("reuse")));
        assertEquals("pooled", requests.getLast().get("msg_id"));
        assertEquals(2, requests.size());
      }
    } finally {
      server.stop(0);
    }
  }

  private JdbcDatabase database(String name) {
    return new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve(name + ".db"), "", "");
  }

  private MessageEvent message(String type, String id, Instant time, String index) {
    var raw = new LinkedHashMap<String, Object>();
    raw.put("id", id);
    raw.put("timestamp", time.toString());
    raw.put("content", "hello");
    raw.put("message_scene", Map.of("ext", List.of("msg_idx=" + index)));
    if (type.startsWith("GROUP")) {
      raw.put("group_openid", "group");
      raw.put("author", Map.of("member_openid", "member"));
    } else raw.put("author", Map.of("user_openid", "user"));
    return (MessageEvent) new QqEventCodec().normalize(bot, Map.of("t", type, "d", raw));
  }

  private static void await(CompletionStage<ApiResponse> response) throws Exception {
    response.toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  private static HttpServer server(List<Map<String, Object>> requests) throws Exception {
    return server(
        requests,
        request -> "platform quota rejection".equals(request.get("content")) ? 40034128 : 0);
  }

  private static HttpServer server(
      List<Map<String, Object>> requests, ToIntFunction<Map<String, Object>> errorCode)
      throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try {
            String answer;
            int status = 200;
            if (exchange.getRequestURI().getPath().equals("/app/getAppAccessToken")) {
              answer = "{\"access_token\":\"test\",\"expires_in\":7200}";
            } else {
              var request =
                  QqJson.map(
                      new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              request.put("_path", exchange.getRequestURI().getPath());
              requests.add(request);
              int code = errorCode.applyAsInt(request);
              if (code != 0) {
                status = 400;
                answer = "{\"err_code\":" + code + "}";
              } else answer = "{\"id\":\"sent\"}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
          } finally {
            exchange.close();
          }
        });
    server.start();
    return server;
  }
}
