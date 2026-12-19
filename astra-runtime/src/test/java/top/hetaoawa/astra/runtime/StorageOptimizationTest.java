package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

class StorageOptimizationTest {
  @TempDir Path temp;

  @Test
  void cleanupIndexesAreCreatedAndMigrationIsIdempotentWhenIndexesAlreadyExist() {
    String url = "jdbc:sqlite:" + temp.resolve("v7-idempotent.db");
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      assertEquals(
          9, db.jdbc.queryForObject("SELECT version FROM astra_schema_version", Integer.class));
      var indexNames =
          new HashSet<>(
              db.jdbc.query(
                  "SELECT name FROM sqlite_master WHERE type='index'", (r, n) -> r.getString(1)));
      for (String expected :
          List.of(
              "astra_history_chat_msg",
              "astra_history_chat_bot_recall_desc",
              "astra_history_occurred",
              "astra_msg_idx_chat_hash",
              "astra_msg_idx_record",
              "astra_events_completed",
              "astra_reply_contexts_expires",
              "astra_outbound_created",
              "astra_reply_sequences_expires",
              "astra_archive_received",
              "astra_quotas_expires",
              "astra_rate_state_expires")) {
        assertTrue(indexNames.contains(expected), "Missing index: " + expected);
      }
      // Simulate a database at version 6 whose indexes were already applied manually before upgrade.
      db.jdbc.update("UPDATE astra_schema_version SET version=6");
    }
    try (var reopened = new JdbcDatabase("sqlite", url, "", "")) {
      assertEquals(
          9,
          reopened.jdbc.queryForObject("SELECT version FROM astra_schema_version", Integer.class));
    }
  }

  @Test
  @SuppressWarnings("removal")
  void compactCodecAndZlibPreserveInboundOutboundAndLegacyMessages() {
    String url = "jdbc:sqlite:" + temp.resolve("compact-history.db");
    var codec = new QqEventCodec();
    var bot = new BotId("app-compact", "production");
    var raw =
        Map.<String, Object>of(
            "id",
            "msg-compact-1",
            "group_openid",
            "grp-1",
            "group_id",
            "grp-1",
            "content",
            "hello world with repeated payload padding to exceed compression threshold "
                + "0123456789abcdef ".repeat(12),
            "timestamp",
            "2026-11-27T12:00:00Z",
            "author",
            Map.of(
                "member_openid",
                "member-1",
                "username",
                "Alice",
                "member_nickname",
                "AliceInGroup",
                "avatar",
                "https://example.com/avatar.png",
                "union_openid",
                "union-1"),
            "attachments",
            List.of(
                Map.of(
                    "url",
                    "https://example.com/file.png",
                    "filename",
                    "file.png",
                    "content_type",
                    "image/png",
                    "size",
                    12345)),
            "message_scene",
            Map.of("source", "default", "ext", List.of("msg_idx=REFIDX_compact_1")));
    var envelope = Map.<String, Object>of("t", "GROUP_MESSAGE_CREATE", "id", "evt-1", "d", raw);
    var event = (MessageEvent) codec.normalize(bot, envelope);

    // EventCodec.encode/decode uses compact message encoding without duplicating raw/content.
    String encodedEvent = codec.encode(event);
    assertTrue(encodedEvent.contains("\"messageCompact\":true"));
    var decodedEvent = (MessageEvent) codec.decode(encodedEvent);
    assertEquals(event.message(), decodedEvent.message());
    assertEquals(event.message().content(), decodedEvent.message().content());

    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      var history = new JdbcHistory(db, true, codec);
      history.observe(event);

      String stored =
          db.jdbc.queryForObject(
              "SELECT message_json FROM astra_history WHERE message_id=?",
              String.class,
              "msg-compact-1");
      assertNotNull(stored);
      assertTrue(stored.startsWith("ZLIB:"), "Expected compressed storage");
      String decompressed = JsonSupport.decompressIfNeeded(stored);
      assertTrue(decompressed.contains("\"_astra_v\":2"));
      assertFalse(decompressed.contains("\"content\":{"));
      assertFalse(decompressed.contains("\"segments\":["));
      String legacyFullJson = JsonSupport.write(event.message());
      assertTrue(
          stored.length() < legacyFullJson.length() / 2,
          "Expected significant shrinkage: stored="
              + stored.length()
              + " vs legacy="
              + legacyFullJson.length());

      var loaded = history.findByIndex(event.chat(), "REFIDX_compact_1").orElseThrow();
      assertEquals(event.message(), loaded.message());
      assertEquals(raw, loaded.message().content().metadata().raw());
      assertEquals("Alice", loaded.message().content().author().username());

      // Legacy plaintext full Message JSON remains readable.
      var legacyMsg =
          new Message(
              "msg-legacy-1",
              "",
              "legacy text",
              List.of(new Message.Segment("text", Map.of("text", "legacy text"))),
              false,
              Map.of("id", "msg-legacy-1"));
      String legacyRecordKey = Keys.join(event.chat().key(), "msg-legacy-1", "");
      db.jdbc.update(
          "INSERT INTO"
              + " astra_history(record_key,event_key,bot_key,chat_key,chat_json,actor_key,"
              + "actor_json,message_id,message_index,message_json,occurred_at,outgoing_flag,"
              + "recalled_flag,recalled_at,recall_api_flag,recall_notice_flag,processing_state)"
              + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0,NULL,0,0,'DONE')",
          legacyRecordKey,
          Keys.join("legacy-evt"),
          bot.key(),
          event.chat().key(),
          JsonSupport.write(event.chat()),
          null,
          null,
          "msg-legacy-1",
          "",
          JsonSupport.write(legacyMsg),
          event.data().occurredAt().minusSeconds(10).toEpochMilli(),
          0);
      var loadedLegacy = history.find(event.chat(), "msg-legacy-1", "").orElseThrow();
      assertEquals("legacy text", loadedLegacy.message().text());
      assertEquals(1, loadedLegacy.message().segments().size());

      // Outbound messages preserve custom segments as-is.
      var outboundEvent =
          new MessageEvent(
              new EventData(
                  Keys.join("outbound", "job-1"),
                  "API_MESSAGE_SENT",
                  "",
                  event.chat(),
                  null,
                  event.data().occurredAt().plusSeconds(1),
                  Map.of("content", "outbound")),
              new Message(
                  "msg-out-1",
                  "",
                  "outbound",
                  List.of(new Message.Segment("attachment", Map.of("filename", "a.png"))),
                  false,
                  Map.of("content", "outbound")));
      history.save(outboundEvent, true);
      var loadedOutbound = history.find(event.chat(), "msg-out-1", "").orElseThrow();
      assertTrue(loadedOutbound.outgoing());
      assertEquals("a.png", loadedOutbound.message().segments().getFirst().data().get("filename"));
    }
  }

  @Test
  void consolidatedSavePreservesMultipleRecallSourcesAndDescOrder() {
    String url = "jdbc:sqlite:" + temp.resolve("recall-order.db");
    var bot = new BotId("app-recall", "production");
    var channel = new ChatRef(bot, Scene.CHANNEL, "ch-1", "guild-1");
    var actor = new Identity(bot, EntityType.USER, "guild_user_id", "u-1");
    var now = Instant.parse("2026-11-27T12:00:00Z");

    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      var history = new JdbcHistory(db, true);
      history.recallSucceeded(channel, "m-recall", now, Keys.join("api-recall"));
      history.observe(
          new MessageRecallEvent(
              new EventData(
                  Keys.join("notice-recall"), "MESSAGE_DELETE", "ev-r", channel, actor, now, Map.of()),
              "m-recall",
              ""));
      var original =
          new MessageEvent(
              new EventData(
                  Keys.join("orig"), "MESSAGE_CREATE", "ev-m", channel, actor, now, Map.of()),
              new Message("m-recall", "REFIDX_r1", "recalled body", List.of(), false, Map.of()));
      history.observe(original);

      var loaded = history.findByIndex(channel, "REFIDX_r1").orElseThrow();
      assertTrue(loaded.recalled());
      assertEquals("RECEIVED", loaded.processingState());
      assertEquals(
          Set.of(History.RecallSource.API_SUCCESS, History.RecallSource.PLATFORM_NOTICE),
          loaded.recallSources());

      // Same-millisecond tie-breaking uses record_key DESC.
      var mA =
          new MessageEvent(
              new EventData(Keys.join("eA"), "MESSAGE_CREATE", "", channel, actor, now, Map.of()),
              new Message("id-A", "", "A", List.of(), false, Map.of()));
      var mB =
          new MessageEvent(
              new EventData(Keys.join("eB"), "MESSAGE_CREATE", "", channel, actor, now, Map.of()),
              new Message("id-B", "", "B", List.of(), false, Map.of()));
      history.observe(mA);
      history.observe(mB);
      var page = history.search(new History.Query(bot, channel, null, null, null, null, 0, 10));
      assertEquals(3, page.items().size());
      assertTrue(page.items().get(0).recordKey().compareTo(page.items().get(1).recordKey()) > 0);
      assertTrue(page.items().get(1).recordKey().compareTo(page.items().get(2).recordKey()) > 0);
    }
  }

  @Test
  void directoryCachesReadsThrottlesLastSeenWritesAndInvalidatesDissolvedGroups() {
    String url = "jdbc:sqlite:" + temp.resolve("dir-cache.db");
    var bot = new BotId("app-dir", "production");
    var policy = new BotPolicy(bot, 2, 10, "shared", true);
    var group = new ChatRef(bot, Scene.GROUP, "g-1", "");
    var groupId = new Identity(bot, EntityType.GROUP, "group_openid", "g-1");
    var user = new Identity(bot, EntityType.USER, "member_openid", "u-1");
    var t0 = Instant.parse("2026-11-27T12:00:00Z");

    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      var directory = new JdbcDirectory(db, List.of(policy), Duration.ofMinutes(5));
      directory.upsert(groupId, Map.of("group_name", "Dev"), "GROUP_MESSAGE_CREATE", t0, null, null, true);
      directory.upsert(
          user,
          Map.of("username", "Alice", "member_role", "member"),
          "GROUP_MESSAGE_CREATE",
          t0,
          "union-a",
          group,
          true);

      // Within 5-minute window with no field change: memory updates lastSeen, DB write is throttled.
      var t30s = t0.plusSeconds(30);
      directory.upsert(
          user,
          Map.of("username", "Alice", "member_role", "member"),
          "GROUP_MESSAGE_CREATE",
          t30s,
          "union-a",
          group,
          true);
      assertEquals(t30s, directory.find(user).orElseThrow().lastSeen());
      assertEquals(
          t0.toEpochMilli(),
          db.jdbc.queryForObject(
              "SELECT last_seen FROM astra_profiles WHERE identity_key=?",
              Long.class,
              user.key()));
      assertEquals(
          t0.toEpochMilli(),
          db.jdbc.queryForObject(
              "SELECT last_seen FROM astra_members WHERE relation_key=?",
              Long.class,
              Keys.join(group.key(), user.key())));

      // Field change flushes to DB immediately even inside throttle window.
      var t60s = t0.plusSeconds(60);
      directory.upsert(
          user,
          Map.of("username", "Alice2", "member_role", "admin"),
          "GROUP_MESSAGE_CREATE",
          t60s,
          "union-a",
          group,
          true);
      assertEquals(
          t60s.toEpochMilli(),
          db.jdbc.queryForObject(
              "SELECT last_seen FROM astra_profiles WHERE identity_key=?",
              Long.class,
              user.key()));
      assertEquals(
          t60s.toEpochMilli(),
          db.jdbc.queryForObject(
              "SELECT last_seen FROM astra_members WHERE relation_key=?",
              Long.class,
              Keys.join(group.key(), user.key())));

      // Past throttle window with unchanged fields flushes last_seen to DB.
      var t7m = t0.plus(Duration.ofMinutes(7));
      directory.upsert(
          user,
          Map.of("username", "Alice2", "member_role", "admin"),
          "GROUP_MESSAGE_CREATE",
          t7m,
          "union-a",
          group,
          true);
      assertEquals(
          t7m.toEpochMilli(),
          db.jdbc.queryForObject(
              "SELECT last_seen FROM astra_profiles WHERE identity_key=?",
              Long.class,
              user.key()));

      // Dissolving group updates cache and clears cached memberships.
      directory.dissolveGroup(groupId);
      assertTrue(directory.isGroupDissolved(groupId));
      assertTrue(directory.find(groupId).isEmpty());
      assertTrue(directory.members(group, 0, 10).items().isEmpty());
    }
  }

  @Test
  void lateMemberEventDoesNotReplaceFieldsWhenCacheIsCold() {
    String url = "jdbc:sqlite:" + temp.resolve("late-member.db");
    var bot = new BotId("app-dir", "production");
    var group = new ChatRef(bot, Scene.GROUP, "g-1", "");
    var user = new Identity(bot, EntityType.USER, "member_openid", "u-1");
    var observed = Instant.parse("2026-11-27T12:00:00Z");
    String source = "GROUP_MESSAGE_CREATE";

    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      new JdbcDirectory(db, List.of())
          .upsert(user, Map.of("nick", "Current"), source, observed, null, group, true);

      var directory = new JdbcDirectory(db, List.of());
      directory.upsert(
          user, Map.of("nick", "Old"), source, observed.minusSeconds(10), null, group, false);
      var unchanged = directory.relationships(group, true, 0, 10).items().getFirst();
      assertEquals(Map.of("nick", "Current"), unchanged.fields());
      assertTrue(unchanged.active());
      assertEquals(observed, unchanged.observedAt());

      var later = observed.plusSeconds(10);
      directory.upsert(user, Map.of("roles", List.of("member")), source, later, null, group, true);
      var updated = directory.relationships(group, true, 0, 10).items().getFirst();
      assertEquals(Map.of("nick", "Current", "roles", List.of("member")), updated.fields());
      assertTrue(updated.active());
      assertEquals(later, updated.observedAt());
    }
  }

  @Test
  void overlappingObservationDoesNotMakeDissolvedGroupVisible() throws Exception {
    String url = "jdbc:sqlite:" + temp.resolve("dissolution-race.db");
    var bot = new BotId("app-dir", "production");
    var groupId = new Identity(bot, EntityType.GROUP, "group_openid", "g-1");
    var observed = Instant.parse("2026-11-27T12:00:00Z");
    String source = "GROUP_MESSAGE_CREATE";
    var mergingFields = new CountDownLatch(1);
    var continueObservation = new CountDownLatch(1);
    var fields =
        new LinkedHashMap<String, Object>(Map.of("group_name", "Updated")) {
          @Override
          public void forEach(BiConsumer<? super String, ? super Object> action) {
            mergingFields.countDown();
            try {
              assertTrue(continueObservation.await(15, TimeUnit.SECONDS));
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
              throw new AssertionError(error);
            }
            super.forEach(action);
          }
        };

    try (var db = new JdbcDatabase("sqlite", url, "", "");
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var directory = new JdbcDirectory(db, List.of());
      directory.upsert(
          groupId, Map.of("group_name", "Original"), source, observed, null, null, true);
      var observation =
          executor.submit(
              () ->
                  directory.upsert(
                      groupId, fields, source, observed.plusSeconds(10), null, null, true));
      Future<?> dissolution;
      try {
        assertTrue(mergingFields.await(5, TimeUnit.SECONDS));
        var dissolving = new CountDownLatch(1);
        dissolution =
            executor.submit(
                () -> {
                  dissolving.countDown();
                  directory.dissolveGroup(groupId);
                });
        assertTrue(dissolving.await(5, TimeUnit.SECONDS));
        try {
          dissolution.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException waitingForObservation) {
          // Dissolving may wait for the observation to finish.
        }
      } finally {
        continueObservation.countDown();
      }
      observation.get(5, TimeUnit.SECONDS);
      dissolution.get(5, TimeUnit.SECONDS);

      assertTrue(new JdbcDirectory(db, List.of()).isGroupDissolved(groupId));
      assertTrue(directory.isGroupDissolved(groupId));
      assertTrue(directory.find(groupId).isEmpty());
    }
  }

  @Test
  void outboundQueueDeduplicatesRepeatedObserveInSameProcess() {
    var bot = new BotId("app-dedup", "production");
    var codec = new QqEventCodec();
    var policy = new BotPolicy(bot, 1, 16, "", false);
    var raw =
        Map.<String, Object>of(
            "id",
            "msg-dedup-1",
            "group_openid",
            "grp-dedup",
            "content",
            "hi",
            "timestamp",
            Instant.now().toString(),
            "author",
            Map.of("member_openid", "m-1", "user_openid", "u-1"));
    var event =
        (MessageEvent)
            codec.normalize(bot, Map.of("t", "GROUP_MESSAGE_CREATE", "id", "ev-1", "d", raw));
    var calls = new AtomicInteger();
    OutboundStore countingStore =
        new OutboundStore() {
          public void rememberReply(String chatKey, String messageId, long expiresAt, int maximum) {}

          public Reply claimReply(
              String chatKey,
              String messageId,
              long now,
              Integer expectedSequence,
              Set<String> excluded) {
            return null;
          }

          public GroupSender groupSender(String chatKey, String messageId, long now) {
            return null;
          }

          public Reply claimGroupReply(
              GroupReply group,
              String messageId,
              long now,
              Integer expectedSequence,
              Set<String> excluded) {
            return null;
          }

          public void checkGroupReply(GroupReply group, Reply reply, long now) {}

          public long startGroupReply(String jobId, GroupReply group, Reply reply, long now) {
            return -1;
          }

          public long continueStarted(String jobId, GroupReply group, Reply reply, long now) {
            return -1;
          }

          public boolean retryRejectedReply(
              String jobId,
              String chatKey,
              String messageId,
              GroupReply group,
              long generation,
              boolean quotaRejected,
              long now,
              long expiresAt) {
            return false;
          }

          public void finishGroupReply(
              String jobId,
              String state,
              String result,
              GroupReply group,
              long generation,
              boolean quotaRejected,
              long now,
              long expiresAt) {}

          public void reserve(String id, String botKey, String owner) {}

          public boolean start(String id) {
            return false;
          }

          public void finish(String id, String state, String result) {}

          public void cancel(String botKey, String owner) {}

          public void recover(boolean durable) {}

          public int nextReply(String key, int maximum) {
            return 1;
          }

          @Override
          public void observeGroupReply(
              String chatKey,
              String messageId,
              long occurredAt,
              long expiresAt,
              boolean fullMode,
              String adminOpenid,
              Boolean adminHasRole,
              GroupSender sender) {
            calls.incrementAndGet();
          }
        };
    var creds =
        new BotCredentials(
            bot, "secret", java.net.URI.create("http://127.0.0.1:1"), Duration.ofSeconds(1));
    var routes = new RouteCatalog();
    var limits =
        new OutboundLimits(
            bot,
            routes,
            new OutboundLimits.Policy(
                OutboundLimits.Certification.UNVERIFIED,
                1,
                ZoneId.of("UTC"),
                Duration.ofSeconds(1),
                List.of()),
            new QuotaStore() {
              public Denied reserve(List<Charge> charges, long now) {
                return null;
              }

              public Denied check(List<Charge> charges, long now) {
                return null;
              }

              public State load(String key, long now) {
                return null;
              }

              public void save(String key, String value, long expiresAt) {}

              public void cleanup(long now) {}
            });
    var apis = Map.of(bot, new DirectQqApi(creds, routes, limits));

    try (var queue1 =
        new OutboundQueue(
            new MemoryEventQueue(List.of(policy)),
            countingStore,
            apis,
            (job, resp, err) -> {},
            Map.of(),
            (u, union) -> false)) {
      queue1.observe(event);
      queue1.observe(event);
      assertEquals(1, calls.get());
    }
    // A new OutboundQueue instance (e.g. after restart) observes again for recovery safety.
    try (var queue2 =
        new OutboundQueue(
            new MemoryEventQueue(List.of(policy)),
            countingStore,
            apis,
            (job, resp, err) -> {},
            Map.of(),
            (u, union) -> false)) {
      queue2.observe(event);
      assertEquals(2, calls.get());
    }
  }

  @Test
  void runtimeLeaseRenewsWithConfiguredIntervalAndReleasesOnClose() throws Exception {
    String url = "jdbc:sqlite:" + temp.resolve("lease.db");
    try (var db = new JdbcDatabase("sqlite", url, "", "")) {
      long initialExpiry;
      try (var lease = new JdbcRuntimeLease(db, Duration.ofMillis(800), Duration.ofMillis(150))) {
        assertTrue(lease.valid());
        initialExpiry =
            db.jdbc.queryForObject(
                "SELECT expires_at FROM astra_runtime_lock WHERE lock_id=1", Long.class);
        Thread.sleep(350);
        assertTrue(lease.valid());
        long renewedExpiry =
            db.jdbc.queryForObject(
                "SELECT expires_at FROM astra_runtime_lock WHERE lock_id=1", Long.class);
        assertTrue(renewedExpiry > initialExpiry, "Expected lease expiry to advance on renewal");
      }
      assertEquals(
          0,
          db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_runtime_lock", Integer.class));
    }
  }
}
