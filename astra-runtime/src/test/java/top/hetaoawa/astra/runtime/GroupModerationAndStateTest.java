package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

class GroupModerationAndStateTest {
  private final BotId bot = new BotId("bot", "production");
  private final ChatRef chat = new ChatRef(bot, Scene.GROUP, "g", "");
  private final Identity group = new Identity(bot, EntityType.GROUP, "group_openid", "g");
  private final QqEventCodec codec = new QqEventCodec();
  @TempDir Path temp;

  @Test
  void lateWriteAndReadFailuresCannotEraseRestoredRelationsOrReplySequences() throws Exception {
    try (var db = database(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var directory = directory(db);
      var history = new JdbcHistory(db, true);
      var observer = new ApiObservations(directory, history);
      var self = observer.botSelf(bot, new StubApi(call -> fail()));
      var store = new JdbcOutboundStore(db);
      for (String recovery : List.of("GROUP_ADD_ROBOT", "FRIEND_ADD", "C2C_MESSAGE_CREATE")) {
        boolean isGroup = recovery.equals("GROUP_ADD_ROBOT");
        var target = isGroup ? group : new Identity(bot, EntityType.USER, "user_openid", "u");
        var conversation = isGroup ? chat : new ChatRef(bot, Scene.C2C, "u", "");
        String path = isGroup ? "/v2/groups/g/" : "/v2/users/u/";
        var post = job("POST", path + "messages");
        var get = job("GET", path + "info");
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var responses = new ArrayList<Future<?>>();
        for (var request : List.of(post, get)) {
          responses.add(workers.submit(() -> {
            observer.before(request);
            observer.starting(request);
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            observer.after(request, null, failure(isGroup ? "40034101" : "40181001"));
            return null;
          }));
        }
        try {
          assertTrue(entered.await(5, TimeUnit.SECONDS));
          if (!recovery.equals("C2C_MESSAGE_CREATE")) {
            observer.after(job("GET", path + "info"), null, failure(isGroup ? "40054003" : "40054004"));
            assertTrue(directory.unavailable(target));
          }
          var added = normalize(recovery, isGroup ? Map.of("group_openid", "g")
              : Map.of("openid", "u", "author", Map.of("user_openid", "u"), "id", "new"));
          directory.observe(added);
          observer.observe(added);
          if (isGroup) {
            directory.observe(memberEvent("ADD", "new-member", 1));
            var read = job("GET", path + "bot_state");
            observer.before(read);
            observer.starting(read);
            observer.after(read, response(Map.of("member_openid", "self")), null);
          }
          store.rememberReply(conversation.key(), recovery, System.currentTimeMillis() + 60000, 4);
          assertEquals(1, store.claimReply(conversation.key(), recovery, System.currentTimeMillis()).sequence());
        } finally {
          release.countDown();
        }
        for (var response : responses) response.get(5, TimeUnit.SECONDS);
        assertFalse(directory.unavailable(target));
        assertTrue(directory.find(target).isPresent());
        observer.check(post);
        assertEquals(2, store.claimReply(conversation.key(), recovery, System.currentTimeMillis()).sequence());
        assertEquals("FAILED", history.find(conversation, "outbound:" + post.id(), null)
            .orElseThrow().processingState());
        if (isGroup) {
          assertEquals(1, directory.members(chat, 0, 10).items().size());
          assertTrue(self.cached().groups().containsKey("g"));
        }
      }
    }
  }

  @Test
  void membershipLossClearsMembersAndBlocksLateRefreshUntilRejoin() {
    try (var db = database()) {
      var directory = directory(db);
      var observer = new ApiObservations(directory, new JdbcHistory(db, false));
      for (String code : List.of("40034101", "40054003")) {
        directory.observe(memberEvent("ADD", "a", 1));
        var read = job("GET", "/v2/groups/g/info");
        observer.before(read);
        observer.starting(read);
        var late = job("GET", "/v2/groups/g/info");
        observer.before(late);
        observer.starting(late);
        var send = job("POST", "/v2/groups/g/messages");
        observer.after(send, null, failure(code));
        observer.after(read, response(Map.of("group_name", "late")), null);
        assertFalse(directory.isGroupDissolved(group));
        assertTrue(directory.find(group).isEmpty());
        assertTrue(directory.members(chat, 0, 10).items().isEmpty());
        assertThrows(PlatformException.class, () -> observer.check(send));
        var added = normalize("GROUP_ADD_ROBOT", Map.of("group_openid", "g"));
        directory.observe(added);
        observer.observe(added);
        observer.after(late, response(Map.of("group_name", "stale")), null);
        assertFalse(directory.find(group).orElseThrow().fields().containsKey("group_name"));
        assertDoesNotThrow(() -> observer.check(send));
      }
    }
  }

  @Test
  void onlyGroupInfoFailureDissolvesTheGroupAndPersistsTheExclusion() {
    try (var db = database()) {
      var directory = directory(db);
      var observer = new ApiObservations(directory, new JdbcHistory(db, false));
      observer.after(
          job("GET", "/v2/groups/g/info"), response(Map.of("group_name", "Group")), null);
      directory.observe(memberEvent("ADD", "a", 1));
      directory.observe(memberEvent("ADD", "b", 2));
      for (String path :
          List.of(
              "/v2/groups/g/announces",
              "/v2/groups/g/members/a",
              "/v2/groups/g/members",
              "/v2/groups/g/bot_state",
              "/v2/groups/g/join_request_list",
              "/v2/groups/g/info/child")) {
        observer.after(job("GET", path), null, failure("40011028"));
        assertEquals("Group", directory.find(group).orElseThrow().fields().get("name"));
        assertEquals(2, directory.members(chat, 0, 10).items().size());
      }
      observer.after(job("GET", "/v2/groups/g/info"), null, failure("40011028"));
      assertTrue(directory.find(group).isEmpty());
      assertTrue(directory.relationships(chat, true, 0, 10).items().isEmpty());
      var reopened = directory(db);
      reopened.observe(memberEvent("ADD", "new", 3));
      assertTrue(reopened.isGroupDissolved(group));
      assertTrue(reopened.relationships(chat, true, 0, 10).items().isEmpty());
    }
  }

  @Test
  void invitationRequiresExplicitSourceAndMemberChangeKeepsOptionalEvidence() {
    var invited = request(Map.of("apply_source", "invited", "invited_by", "inviter"));
    assertEquals("inviter", invited.inviter().identity().value());
    assertEquals("invited", invited.applySource());
    var self = request(Map.of("apply_source", "self_apply", "invited_by", "inviter"));
    assertEquals("inviter", self.invitedBy());
    assertNull(self.inviter());
    assertNull(request(Map.of("invited_by", "inviter")).inviter());
    assertNull(request(Map.of("apply_source", "invited", "invited_by", " ")).inviter());
    assertNull(request(Map.of("apply_source", "invited")).inviter());

    var event =
        (NoticeEvent)
            normalize(
                "GROUP_MEMBER_ADD",
                Map.of(
                    "group_openid",
                    "g",
                    "member_openid",
                    "applicant",
                    "apply_source",
                    "invited",
                    "invited_by",
                    "inviter",
                    "op_member_openid",
                    "operator",
                    "join_request_id",
                    "request",
                    "user",
                    Map.of("username", "Name", "avatar", "avatar", "member_role", "admin")));
    var change = event.memberChange();
    assertEquals("inviter", change.inviter().identity().value());
    assertEquals("inviter", change.invitedBy());
    assertEquals("operator", change.operator().identity().value());
    assertEquals("invited", change.applySource());
    assertEquals("request", change.joinRequestId());
    assertEquals("Name", change.target().username());
    assertEquals("admin", change.target().memberRole());
    assertThrows(UnsupportedOperationException.class, () -> change.raw().put("extra", true));
    assertEquals(event, codec.decode(codec.encode(event)));
    var older = QqJson.map(codec.encode(event));
    QqJson.object(older.get("memberChange")).remove("inviter");
    var decoded = ((NoticeEvent) codec.decode(QqJson.write(older))).memberChange();
    assertEquals("invited", decoded.applySource());
    assertEquals("Name", decoded.target().username());
  }

  @Test
  void weakEvidenceKeepsDepartedMembersInactiveInWarmAndColdCaches() {
    try (var db = database()) {
      var warm = directory(db);
      for (String member : List.of("mentioned", "inviter", "operator")) {
        warm.observe(memberEvent("ADD", member, 1));
        warm.observe(memberEvent("REMOVE", member, 2));
      }
      var mention =
          normalize(
              "GROUP_MESSAGE_CREATE",
              Map.of(
                  "id",
                  "message",
                  "group_openid",
                  "g",
                  "timestamp",
                  3,
                  "author",
                  Map.of("member_openid", "author"),
                  "mentions",
                  List.of(Map.of("member_openid", "mentioned", "username", "Mention"))));
      var request =
          normalize(
              "GROUP_JOIN_REQUEST",
              Map.of(
                  "group_openid",
                  "g",
                  "member_openid",
                  "applicant",
                  "timestamp",
                  4,
                  "apply_source",
                  "invited",
                  "invited_by",
                  "inviter",
                  "op_member_openid",
                  "operator"));
      for (var cache : List.of(warm, directory(db))) {
        cache.observe(mention);
        cache.observe(request);
        var relations = cache.relationships(chat, true, 0, 10).items();
        assertEquals(
            List.of("author"),
            relations.stream()
                .filter(MemberRelation::active)
                .map(r -> r.member().value())
                .toList());
        assertEquals(3, relations.stream().filter(r -> !r.active()).count());
        assertTrue(
            relations.stream()
                .filter(r -> !r.active())
                .allMatch(r -> r.source().equals("GROUP_MEMBER_REMOVE")));
      }
      var cold = directory(db);
      cold.observe(
          normalize(
              "GROUP_MEMBER_ADD",
              Map.of(
                  "group_openid",
                  "g",
                  "member_openid",
                  "inviter",
                  "timestamp",
                  5,
                  "username",
                  "Returned",
                  "member_nickname",
                  "In group",
                  "member_role",
                  "admin")));
      var returned =
          cold.relationships(chat, false, 0, 10).items().stream()
              .filter(r -> r.member().value().equals("inviter"))
              .findFirst()
              .orElseThrow();
      assertEquals("admin", returned.fields().get("member_role"));
      assertEquals("In group", returned.fields().get("member_nickname"));
      assertEquals("Returned", cold.find(returned.member()).orElseThrow().fields().get("username"));
    }
  }

  @Test
  void pendingRequestsUseQueryPaginationAndShareWebhookDecoder() throws Exception {
    Map<String, Object> item =
        Map.of(
            "join_request_id",
            "id",
            "member_openid",
            "applicant",
            "username",
            "Name",
            "apply_source",
            "invited",
            "invited_by",
            "inviter",
            "apply_at",
            "2026-07-22T10:44:00+08:00",
            "verify_info",
            Map.of(
                "method",
                "admin_review_qa",
                "review_qa_list",
                List.of(Map.of("question", "Q", "answer", "A"))));
    var calls = new ArrayList<Call>();
    PlatformApi api =
        new StubApi(
            call -> {
              calls.add(call);
              if (call.query().containsKey("cursor")) return response(Map.of("list", List.of()));
              return response(Map.of("list", List.of(item), "next_cursor", "next+/="));
            });
    var moderation = new Moderation(api, bot, ignored -> Optional.empty());
    var first = await(moderation.listJoinRequests("g"));
    assertEquals(
        new Call(
            "v2_groups_group_openid_join_request_list.get",
            Map.of("group_openid", "g"),
            Map.of("limit", 20),
            Map.of()),
        calls.getFirst());
    assertEquals("next+/=", first.nextCursor());
    var pending = first.items().getFirst();
    var webhookFields = new LinkedHashMap<>(item);
    webhookFields.put("group_openid", "g");
    var webhook = ((RequestEvent) normalize("GROUP_JOIN_REQUEST", webhookFields)).request();
    assertEquals(webhook.applicant().identity(), pending.applicant().identity());
    assertEquals(webhook.inviter(), pending.inviter());
    assertEquals(webhook.applyAt(), pending.applyAt());
    assertEquals(webhook.verifyInfo(), pending.verifyInfo());
    assertEquals("g", pending.groupOpenid());
    var last = await(moderation.listJoinRequests("g", first.nextCursor(), 50));
    assertEquals(Map.of("cursor", "next+/=", "limit", 50), calls.getLast().query());
    assertTrue(last.items().isEmpty());
    assertEquals("", last.nextCursor());
    await(moderation.listJoinRequests("g", null, 1));
    assertEquals(Map.of("limit", 1), calls.getLast().query());
    assertThrows(IllegalArgumentException.class, () -> moderation.listJoinRequests("g", null, 0));
    assertThrows(IllegalArgumentException.class, () -> moderation.listJoinRequests("g", null, 51));
    assertEquals(3, calls.size());
    assertEquals(
        "inviter",
        await(api.moderation().listJoinRequests("g")).items().getFirst().inviter().memberOpenid());
    await(moderation.approveJoin(pending, Moderation.Approval.APPROVE));
    assertEquals(
        "v2_groups_group_openid_approval_join_request_member_openid.post",
        calls.getLast().operation());
    assertEquals(Map.of("group_openid", "g", "member_openid", "applicant"), calls.getLast().path());
    assertEquals(Map.of("op", "approve", "join_request_id", "id"), calls.getLast().body());
    await(moderation.listJoinRequests("g", " \t ", 20));
    assertEquals(Map.of("limit", 20), calls.getLast().query());

    var rejection =
        new Moderation.JoinApproval(Moderation.Approval.DECLINE, "fallback", "Group rules", true);
    await(moderation.approveJoin(pending, rejection));
    assertEquals(
        Map.of(
            "op",
            "decline",
            "join_request_id",
            "id",
            "reject_reason",
            "Group rules",
            "add_to_member_blacklist",
            true),
        calls.getLast().body());
    var noRequestId = GroupJoinRequest.from(bot, "g", Map.of("member_openid", "applicant"));
    await(moderation.approveJoin(noRequestId, rejection));
    assertEquals("fallback", calls.getLast().body().get("join_request_id"));
    await(moderation.approveJoin(noRequestId, Moderation.Approval.DECLINE));
    assertEquals(Map.of("op", "decline"), calls.getLast().body());
  }

  @Test
  void missingAndMalformedOptionalFieldsHaveSafeDefaults() throws Exception {
    var now = Instant.now();
    assertEquals(List.of(), new GroupJoinRequestPage(null, null).items());
    assertEquals(Map.of(), new BotSelfIdentity(bot, null, null, null).groups());
    assertThrows(
        NullPointerException.class,
        () -> new BotSelfIdentity.UserProfile(null, now, BotSelfIdentity.Source.READY));
    assertNull(GroupJoinRequest.from(bot, "g", null).applicant());
    assertNull(BotGroupState.from("g", null, now).memberOpenid());
    assertEquals(List.of(), new GroupMuteSnapshot("g", null, null, now, "test").members());
    assertEquals(List.of(), new GroupMuteSnapshot.GlobalRule(null, null, null).scheduleRules());
    assertEquals(List.of(), new GroupMuteSnapshot.GlobalRule(null, null, null).recurringRules());
    assertEquals(
        List.of(), new GroupMuteSnapshot.RecurringRule(null, null, null, null, null).weekdays());
    assertEquals(List.of(), GroupMuteSnapshot.from("g", null, now).members());
    var malformed =
        Map.of(
            "member_openid",
            "applicant",
            "apply_at",
            "yesterday",
            "bot",
            "false",
            "verify_info",
            Map.of("review_qa_list", List.of("invalid", Map.of("question", "Q"))));
    var page =
        await(
            new Moderation(
                    new StubApi(call -> response(Map.of("list", List.of(42, malformed)))), bot)
                .listJoinRequests("g"));
    var request = page.items().getFirst();
    assertEquals(1, page.items().size());
    assertEquals("", page.nextCursor());
    assertNull(request.applyAt());
    assertNull(request.bot());
    assertEquals(
        List.of(new GroupJoinRequest.ReviewQA("Q", null)), request.verifyInfo().reviewQaList());
    var blank = await(new StubApi(call -> response(null)).moderation().listJoinRequests("g"));
    assertEquals(new GroupJoinRequestPage(List.of(), ""), blank);
  }

  @Test
  void bothAlreadyRecalledCodesRecordStateWithoutInventingTimeOrChangingOtherRecords()
      throws Exception {
    try (var db = database()) {
      var history = new JdbcHistory(db, true);
      var observer = new ApiObservations(directory(db), history);
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/app/getAppAccessToken"))
              reply(exchange, 200, "{\"access_token\":\"test-token\",\"expires_in\":\"7200\"}");
            else {
              int code = path.endsWith("/other") ? 40064009 : 40064010;
              reply(exchange, 400, QqJson.write(Map.of("code", 11255, "err_code", code)));
            }
          });
      server.start();
      try {
        var direct =
            new DirectQqApi(
                new BotCredentials(
                    bot,
                    "secret",
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    Duration.ofSeconds(3)),
                new RouteCatalog());
        try (var outbound =
            new OutboundQueue(
                new MemoryEventQueue(List.of(new BotPolicy(bot, 1, 10, "", false))),
                new JdbcOutboundStore(db),
                Map.of(bot, direct),
                observer)) {
          var api = outbound.owned("plugin", bot);
          for (var expected : Map.of("other", "40064009", "self", "40064010").entrySet()) {
            var error =
                assertThrows(
                    ExecutionException.class,
                    () ->
                        await(
                            api.raw(
                                "DELETE",
                                "/v2/groups/g/messages/" + expected.getKey(),
                                Map.of(),
                                Map.of())));
            assertEquals(
                expected.getValue(),
                assertInstanceOf(PlatformException.class, error.getCause()).code());
          }
        }
      } finally {
        server.stop(0);
      }
      for (String id : List.of("other", "self", "untouched")) {
        var message =
            (MessageEvent)
                normalize(
                    "GROUP_MESSAGE_CREATE",
                    Map.of(
                        "group_openid",
                        "g",
                        "id",
                        id,
                        "author",
                        Map.of("member_openid", "author")));
        history.save(message, false);
      }
      observer.after(job("DELETE", "/v2/groups/g/messages/untouched"), null, failure("40011028"));
      observer.after(job("GET", "/v2/groups/g/messages/untouched"), null, failure("40064010"));
      observer.after(job("DELETE", "/v2/groups/g/messages/missing"), null, failure("40064010"));
      new JdbcHistory(db, false).observeAlreadyRecalled(chat, "untouched");
      for (String id : List.of("other", "self")) {
        var record = history.find(chat, id, null).orElseThrow();
        assertTrue(record.recalled());
        assertNull(record.recalledAt());
        assertEquals(Set.of(History.RecallSource.API_SUCCESS), record.recallSources());
        assertEquals("author", record.actor().value());
      }
      assertFalse(history.find(chat, "untouched", null).orElseThrow().recalled());
      var placeholder = history.find(chat, "missing", null).orElseThrow();
      assertEquals("RECALL_PLACEHOLDER", placeholder.processingState());
      assertTrue(placeholder.recalled());
      assertNull(placeholder.recalledAt());

      Instant known = Instant.parse("2026-07-21T00:00:00Z");
      history.recallSucceeded(chat, "other", known, "known-recall");
      observer.after(job("DELETE", "/v2/groups/g/messages/other"), null, failure("40064009"));
      assertEquals(known, history.find(chat, "other", null).orElseThrow().recalledAt());
    }
  }

  @Test
  void alreadyRecalledZeroChangedRowsDoNotInsertAnotherPlaceholder() {
    try (var db = database()) {
      var history = new JdbcHistory(db, true);
      history.observeAlreadyRecalled(chat, "recalled");
      // Emulate MySQL useAffectedRows=true for an update that changes nothing.
      db.jdbc.execute(
          """
          CREATE TRIGGER skip_recall_noop BEFORE UPDATE ON astra_history
          WHEN OLD.recalled_flag=1 AND OLD.recall_api_flag=1
          BEGIN SELECT RAISE(IGNORE); END
          """);
      history.observeAlreadyRecalled(chat, "recalled");
      assertEquals(1, db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_history", Integer.class));
      var existing = history.find(chat, "recalled", null).orElseThrow();
      assertTrue(existing.recalled());
      assertNull(existing.recalledAt());
    }
  }

  @Test
  void typedMuteAndBotStateQueriesAlsoProjectRawApiObservations() throws Exception {
    try (var db = database()) {
      var directory = directory(db);
      var observer = new ApiObservations(directory, new JdbcHistory(db, false));
      var mute =
          Map.<String, Object>of(
              "global_rule",
                  Map.of(
                      "mode", "schedule",
                      "schedule_rules",
                          List.of(
                              Map.of(
                                  "task_id",
                                  "once",
                                  "enabled",
                                  false,
                                  "start_at",
                                  "2026-07-22T10:44:00+08:00",
                                  "end_at",
                                  "2026-07-22T11:44:00+08:00")),
                      "recurring_rules",
                          List.of(
                              Map.of(
                                  "task_id",
                                  "recurring",
                                  "enabled",
                                  true,
                                  "weekdays",
                                  List.of(1, 7),
                                  "start_time",
                                  "23:05",
                                  "end_time",
                                  "01:05"))),
              "members",
                  List.of(
                      Map.of(
                          "member_openid",
                          "muted",
                          "username",
                          "Muted",
                          "union_openid",
                          "union",
                          "mute_expire_at",
                          "2026-08-05T11:23:04+08:00")));
      var state =
          Map.<String, Object>of(
              "member_openid",
              "my-member",
              "member_role",
              "owner",
              "allow_proactive_msg",
              false,
              "recv_msg_setting",
              "all",
              "joined_at",
              "2026-07-22T10:44:00+08:00");
      var api =
          new StubApi(
              call -> {
                assertEquals(Map.of("group_openid", "g"), call.path());
                assertTrue(call.query().isEmpty());
                assertTrue(call.body().isEmpty());
                return switch (call.operation()) {
                  case GroupMuteSnapshot.OPERATION -> response(mute);
                  case BotGroupState.OPERATION -> response(state);
                  default -> throw new AssertionError(call);
                };
              });
      var moderation = new Moderation(api, bot, group -> observer.cachedMuteSettings(bot, group));
      assertTrue(moderation.cachedMuteSettings("g").isEmpty());
      var queried = await(moderation.muteSettings("g"));
      var muteJob = job("GET", "/v2/groups/g/restrict_chat_setting");
      observer.before(muteJob);
      observer.starting(muteJob);
      observer.after(muteJob, response(mute), null);
      var cached = moderation.cachedMuteSettings("g").orElseThrow();
      assertEquals(queried.globalRule(), cached.globalRule());
      assertEquals("schedule", cached.globalRule().mode());
      assertEquals(
          Instant.parse("2026-07-22T02:44:00Z"),
          cached.globalRule().scheduleRules().getFirst().startAt());
      var recurring = cached.globalRule().recurringRules().getFirst();
      assertEquals(List.of(1, 7), recurring.weekdays());
      assertEquals(LocalTime.of(1, 5), recurring.endTime());
      assertEquals(
          Instant.parse("2026-08-05T03:23:04Z"), cached.members().getFirst().muteExpireAt());
      assertEquals(GroupMuteSnapshot.OPERATION, cached.source());
      assertNotNull(cached.observedAt());
      assertEquals("owner", await(moderation.botState("g")).memberRole());
      var stateJob = job("GET", "/v2/groups/g/bot_state");
      observer.before(stateJob);
      observer.starting(stateJob);
      observer.after(stateJob, response(state), null);
      var self = observer.botSelf(bot, api);
      var groupState = await(self.groupState("g"));
      assertEquals("my-member", groupState.memberOpenid());
      assertEquals("owner", groupState.memberRole());
      assertFalse(groupState.allowProactiveMsg());
      assertEquals(BotGroupState.OPERATION, groupState.source());
      assertNotNull(groupState.observedAt());
      assertEquals(groupState, self.cached().groups().get("g"));
      observer.after(job("GET", "/v2/groups/g/info"), null, failure("40011028"));
      assertTrue(self.cached().groups().isEmpty());
      assertTrue(moderation.cachedMuteSettings("g").isEmpty());
    }
  }

  @Test
  void staleGroupReadsCannotRepopulateSnapshotsAfterMembershipChangesOrDissolution()
      throws Exception {
    var blocked = new java.util.concurrent.atomic.AtomicReference<CountDownLatch>();
    var release = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (var serverWorkers = Executors.newVirtualThreadPerTaskExecutor();
        var db = database()) {
      server.setExecutor(serverWorkers);
      server.createContext(
          "/",
          exchange -> {
            String path = exchange.getRequestURI().getPath();
            switch (path) {
              case "/app/getAppAccessToken" ->
                  reply(exchange, 200, "{\"access_token\":\"test-token\",\"expires_in\":7200}");
              case "/v2/groups/g/info" -> reply(exchange, 400, "{\"code\":40011028}");
              case "/v2/groups/g/bot_state", "/v2/groups/g/restrict_chat_setting" -> {
                var gate = release.get();
                if (gate != null) {
                  blocked.get().countDown();
                  gate.join();
                }
                reply(exchange, 200, "{\"member_openid\":\"self\"}");
              }
              default -> reply(exchange, 404, "{}");
            }
          });
      server.start();
      var directory = directory(db);
      var observations = new ApiObservations(directory, new JdbcHistory(db, false));
      var direct =
          new DirectQqApi(
              new BotCredentials(
                  bot,
                  "secret",
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                  Duration.ofSeconds(8)),
              new RouteCatalog());
      try (var queue =
          new OutboundQueue(
              new MemoryEventQueue(List.of(new BotPolicy(bot, 4, 16, "", false))),
              new JdbcOutboundStore(db),
              Map.of(bot, direct),
              observations)) {
        var api = queue.owned("plugin", bot);
        var self = observations.botSelf(bot, api);
        for (String boundary : List.of("GROUP_DEL_ROBOT", "GROUP_ADD_ROBOT", "dissolve")) {
          await(self.refreshGroupState("g"));
          await(api.moderation().muteSettings("g"));
          assertTrue(self.cached().groups().containsKey("g"));
          assertTrue(observations.cachedMuteSettings(bot, "g").isPresent());

          var gate = new CompletableFuture<Void>();
          var arrived = new CountDownLatch(2);
          blocked.set(arrived);
          release.set(gate);
          try {
            var state = self.refreshGroupState("g");
            var mute = api.moderation().muteSettings("g");
            assertTrue(arrived.await(5, TimeUnit.SECONDS));
            if (boundary.equals("dissolve")) {
              var error =
                  assertThrows(
                      ExecutionException.class,
                      () -> await(api.raw("GET", "/v2/groups/g/info", Map.of(), Map.of())));
              assertEquals(
                  "40011028", assertInstanceOf(PlatformException.class, error.getCause()).code());
            } else {
              var event = normalize(boundary, Map.of("group_openid", "g"));
              directory.observe(event);
              observations.observe(event);
            }
            assertTrue(self.cached().groups().isEmpty());
            assertTrue(observations.cachedMuteSettings(bot, "g").isEmpty());
            gate.complete(null);
            await(state);
            await(mute);
            assertTrue(self.cached().groups().isEmpty());
            assertTrue(observations.cachedMuteSettings(bot, "g").isEmpty());
          } finally {
            release.set(null);
            gate.complete(null);
          }
        }
      } finally {
        server.stop(0);
      }
    }
  }

  @Test
  void pluginModerationUsesBotScopedCacheAndPluginOwnedOutboundCalls() throws Exception {
    var other = new BotId(bot.appId(), "sandbox");
    var stateCalls = new AtomicInteger();
    var queries = new CopyOnWriteArrayList<String>();
    var approvalCalls = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          switch (exchange.getRequestURI().getPath()) {
            case "/app/getAppAccessToken" ->
                reply(exchange, 200, "{\"access_token\":\"test-token\",\"expires_in\":\"7200\"}");
            case "/v2/groups/g/announces" -> {
              queries.add(exchange.getRequestURI().getRawQuery());
              switch (queries.size()) {
                case 1 -> reply(exchange, 200, """
                    {"announces":[{"type":"instruction","read_count":0,"pinned":false},
                    {"type":"announcement","publish_time":"2026-12-11T02:00:00+02:00",
                     "publisher_openid":"u","publisher_name":"A","content":"new","images":["url","",null]},
                    {"type":"announcement","publish_time":"2026-12-10T00:00:00Z","content":"old"}],
                    "next_cursor":"a+/="}
                    """);
                case 2 -> reply(exchange, 200, """
                    {"announces":[{"type":"future","publish_time":"bad","read_count":1.2,"pinned":"false"}]}
                    """);
                case 3, 4 -> reply(exchange, 200, "{}");
                case 5 -> reply(exchange, 403, "{\"code\":11253}");
                default -> reply(exchange, 400, "{\"err_code\":40011028}");
              }
            }
            case "/v2/groups/g/join_request_list" ->
                reply(
                    exchange,
                    200,
                    """
                    {"list":[{"member_openid":"applicant","apply_source":"invited",
                        "invited_by":"inviter","op_member_openid":"operator"}]}
                    """);
            case "/v2/groups/g/restrict_chat_setting" ->
                reply(exchange, 200, "{\"global_rule\":{\"mode\":\"always\"}}");
            case "/v2/groups/wrong/join_request_list" ->
                reply(
                    exchange,
                    200,
                    "{\"list\":[{\"group_openid\":\"g\",\"member_openid\":\"applicant\"}]}");
            case "/users/@me", "/v2/groups/g/bot_state" -> {
              stateCalls.incrementAndGet();
              reply(exchange, 200, "{\"id\":\"bot-user\",\"member_openid\":\"self\"}");
            }
            default -> {
              approvalCalls.incrementAndGet();
              reply(exchange, 404, "{}");
            }
          }
        });
    server.start();
    try (var db = database();
        var sessions = new SessionManager();
        var tasks = new TaskManager()) {
      var policy =
          List.of(new BotPolicy(bot, 1, 10, "", false), new BotPolicy(other, 1, 10, "", false));
      var directory = new JdbcDirectory(db, policy);
      var history = new JdbcHistory(db, false);
      var observer = new ApiObservations(directory, history);
      var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
      var direct =
          new DirectQqApi(
              new BotCredentials(bot, "secret", base, Duration.ofSeconds(3)), new RouteCatalog());
      var directOther =
          new DirectQqApi(
              new BotCredentials(other, "secret", base, Duration.ofSeconds(3)), new RouteCatalog());
      try (var queue =
          new OutboundQueue(
              new MemoryEventQueue(policy),
              new JdbcOutboundStore(db),
              Map.of(bot, direct, other, directOther),
              observer)) {
        var registry = new HandlerRegistry();
        PluginContext context =
            new RuntimeContext(
                "test-plugin",
                bot,
                registry,
                queue,
                directory,
                history,
                sessions,
                tasks,
                new ServiceRegistry(),
                Map.of(),
                new JdbcEventArchive(db, codec, false),
                new PluginRouteTable(),
                observer);
        var moderation = context.api().moderation();
        assertTrue(moderation.cachedMuteSettings("g").isEmpty());
        var request = await(moderation.listJoinRequests("g")).items().getFirst();
        for (var member : List.of(request.applicant(), request.inviter(), request.operator()))
          assertEquals(bot, member.identity().bot());
        await(moderation.muteSettings("g"));
        assertEquals(
            "always",
            context.api().moderation().cachedMuteSettings("g").orElseThrow().globalRule().mode());
        assertEquals(
            List.of("test-plugin", "test-plugin"),
            db.jdbc.queryForList("SELECT plugin_id FROM astra_outbound", String.class));
        var page = await(moderation.listAnnouncements("g"));
        var items = page.items();
        assertEquals("instruction", items.getFirst().type());
        assertFalse(items.getFirst().pinned());
        assertEquals(0, items.getFirst().readCount());
        assertEquals("new", items.get(1).content());
        assertEquals("old", items.get(2).content());
        assertEquals(Instant.parse("2026-12-11T00:00:00Z"), items.get(1).publishTime());
        assertEquals(List.of("url"), items.get(1).images());
        assertThrows(UnsupportedOperationException.class, items::clear);
        var next = await(moderation.listAnnouncements("g", page.nextCursor()));
        assertEquals("", next.nextCursor());
        var unknown = next.items().getFirst();
        assertEquals("future", unknown.type());
        assertNull(unknown.readCount());
        assertNull(unknown.publishTime());
        assertNull(unknown.pinned());
        for (int limit : List.of(1, 50))
          assertTrue(await(moderation.listAnnouncements("g", " ", limit)).items().isEmpty());
        for (int limit : List.of(0, 51))
          assertThrows(IllegalArgumentException.class, () -> moderation.listAnnouncements("g", null, limit));
        assertEquals(List.of("cursor=&limit=10", "cursor=a%2B%2F%3D&limit=10",
            "cursor=&limit=1", "cursor=&limit=50"), queries);
        for (String code : List.of("11253", "40011028")) {
          var error = assertThrows(ExecutionException.class, () -> await(moderation.listAnnouncements("g")));
          assertEquals(code, assertInstanceOf(PlatformException.class, error.getCause()).code());
          assertFalse(directory.isGroupDissolved(group));
        }
        assertEquals(6, queries.size());
        var botB =
            new Moderation(queue.owned("other-plugin", other), other, group -> Optional.empty());
        int before = db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_outbound", Integer.class);
        assertThrows(
            IllegalArgumentException.class,
            () -> botB.approveJoin(request, Moderation.Approval.APPROVE));
        assertEquals(
            before, db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_outbound", Integer.class));
        assertEquals(0, approvalCalls.get());
        var mismatch =
            assertThrows(
                ExecutionException.class, () -> await(moderation.listJoinRequests("wrong")));
        assertInstanceOf(IllegalArgumentException.class, mismatch.getCause());

        var stale = context.services().find(BotSelf.class).orElseThrow();
        assertEquals("bot-user", await(stale.identity()).userId());
        assertEquals("self", await(stale.groupState("g")).memberOpenid());
        assertTrue(await(stale.identity()).groups().containsKey("g"));
        assertEquals(2, stateCalls.get());
        assertEquals(
            0,
            db.jdbc.queryForObject(
                "SELECT COUNT(*) FROM astra_outbound WHERE plugin_id<>'test-plugin'",
                Integer.class));

        registry.enabled("test-plugin", bot, false);
        queue.cancel("test-plugin", bot);
        assertThrows(IllegalStateException.class, stale::cached);
        assertThrows(IllegalStateException.class, stale::identity);
        assertThrows(IllegalStateException.class, stale::refresh);
        assertThrows(IllegalStateException.class, () -> stale.groupState("g"));
        assertThrows(IllegalStateException.class, () -> stale.refreshGroupState("g"));
        assertEquals(2, stateCalls.get());
        int queued = db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_outbound", Integer.class);
        assertThrows(IllegalStateException.class, () -> moderation.listAnnouncements("g"));
        assertEquals(queued, db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_outbound", Integer.class));
        assertEquals(6, queries.size());
        assertThrows(IllegalStateException.class, () -> moderation.listJoinRequests("g"));
        assertThrows(IllegalStateException.class, () -> moderation.cachedMuteSettings("g"));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void overlappingGroupOpenidsKeepEachBotsMuteAndIdentitySnapshotsSeparate() throws Exception {
    try (var db = database()) {
      var observer = new ApiObservations(directory(db), new JdbcHistory(db, false));
      var other = new BotId(bot.appId(), "sandbox");
      var unusedApi =
          new StubApi(
              call -> {
                throw new AssertionError(call);
              });
      for (var id : List.of(bot, other)) {
        String label = id.environment();
        observer.after(job(id, "GET", "/users/@me"), response(Map.of("id", label)), null);
        var state = job(id, "GET", "/v2/groups/g/bot_state");
        var mute = job(id, "GET", "/v2/groups/g/restrict_chat_setting");
        observer.before(state);
        observer.starting(state);
        observer.before(mute);
        observer.starting(mute);
        observer.after(state, response(Map.of("member_openid", "member-" + label)), null);
        observer.after(
            mute,
            response(Map.of("members", List.of(Map.of("member_openid", "muted-" + label)))),
            null);
      }
      for (var id : List.of(bot, other)) {
        var self = observer.botSelf(id, unusedApi);
        assertEquals(id.environment(), await(self.identity()).userId());
        assertEquals("member-" + id.environment(), await(self.groupState("g")).memberOpenid());
        assertEquals(
            "muted-" + id.environment(),
            observer.cachedMuteSettings(id, "g").orElseThrow().members().getFirst().memberOpenid());
      }
      observer.after(job(bot, "GET", "/v2/groups/g/info"), null, failure("40011028"));
      assertTrue(observer.cachedMuteSettings(bot, "g").isEmpty());
      assertTrue(observer.botSelf(bot, unusedApi).cached().groups().isEmpty());
      assertTrue(observer.cachedMuteSettings(other, "g").isPresent());
      assertEquals(
          "member-sandbox",
          await(observer.botSelf(other, unusedApi).groupState("g")).memberOpenid());
    }
  }

  @Test
  void webhookRuntimeLazilyLoadsAndCachesSelfIdentityAndMergesReadyEvidence() throws Exception {
    var profileCalls = new AtomicInteger();
    var groupCalls = new AtomicInteger();
    var retryCalls = new AtomicInteger();
    var profileResponse = new CompletableFuture<Void>();
    var groupResponse = new CompletableFuture<Void>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          int status = 200;
          String payload;
          switch (exchange.getRequestURI().getPath()) {
            case "/app/getAppAccessToken" ->
                payload =
                    """
                    {"access_token":"test-token","expires_in":"7200"}
                    """;
            case "/users/@me" -> {
              profileCalls.incrementAndGet();
              profileResponse.join();
              payload =
                  """
                  {"id":"global","username":"HTTP","union_openid":"union","bot":true}
                  """;
            }
            case "/v2/groups/g/bot_state" -> {
              groupCalls.incrementAndGet();
              groupResponse.join();
              payload =
                  """
                  {"member_openid":"group-self","member_role":"admin"}
                  """;
            }
            case "/v2/groups/retry/bot_state" -> {
              if (retryCalls.incrementAndGet() == 1) {
                status = 403;
                payload = "{\"err_code\":11253}";
              } else {
                payload = "{\"member_openid\":\"after-failure\"}";
              }
            }
            default -> {
              status = 404;
              payload = "{}";
            }
          }
          reply(exchange, status, payload);
        });
    server.start();
    try {
      var config =
          new Binder(
                  new MapConfigurationPropertySource(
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
                          bot.appId(),
                          "astra.bots[0].secret",
                          "test-secret",
                          "astra.bots[0].api-base",
                          "http://127.0.0.1:" + server.getAddress().getPort())))
              .bind("astra", Bindable.of(AstraConfig.class))
              .get();
      var runtime = new AstraRuntime(config);
      try {
        var self = runtime.botSelf(bot);
        assertNull(self.cached().userId());
        var identities = startConcurrent(self::identity);
        profileResponse.complete(null);
        var queried = await(identities.getFirst());
        for (var identity : identities) assertEquals(queried, await(identity));
        assertNull(queried.ready());
        assertEquals(BotSelfIdentity.Source.USERS_ME, queried.api().source());
        assertEquals("global", queried.userId());
        assertEquals("union", queried.unionOpenid());
        assertEquals(queried, await(self.identity()));
        assertEquals(1, profileCalls.get());
        var groupStates = startConcurrent(() -> self.groupState("g"));
        groupResponse.complete(null);
        var state = await(groupStates.getFirst());
        for (var groupState : groupStates) assertEquals(state, await(groupState));
        assertEquals("group-self", state.memberOpenid());
        assertEquals("admin", await(self.groupState("g")).memberRole());
        assertEquals(1, groupCalls.get());
        assertTrue(
            runtime.receive(
                normalize(
                    "READY",
                    Map.of(
                        "user",
                        Map.of(
                            "id", "global", "username", "Gateway", "avatar", "gateway-avatar")))));
        var aggregate = self.cached();
        assertEquals("HTTP", aggregate.username());
        assertEquals("gateway-avatar", aggregate.avatar());
        assertEquals("global", aggregate.userId());
        assertEquals("group-self", aggregate.groups().get("g").memberOpenid());
        assertEquals(BotSelfIdentity.Source.READY, aggregate.ready().source());
        assertNotNull(aggregate.ready().observedAt());
        assertTrue(
            runtime.receive(
                normalize(
                    "READY",
                    Map.of(
                        "timestamp",
                        1,
                        "user",
                        Map.of("id", "global", "avatar", "stale-avatar")))));
        assertEquals(aggregate.ready(), self.cached().ready());
        assertThrows(ExecutionException.class, () -> await(self.groupState("retry")));
        assertEquals("after-failure", await(self.groupState("retry")).memberOpenid());
        assertEquals(2, retryCalls.get());
        await(self.refresh());
        await(self.refreshGroupState("g"));
        assertEquals(2, profileCalls.get());
        assertEquals(2, groupCalls.get());
      } finally {
        profileResponse.complete(null);
        groupResponse.complete(null);
        runtime.destroy();
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void ownerAndMemberRoleEvidenceRemainScoped() {
    try (var db = database()) {
      var directory = new JdbcDirectory(db, List.of(new BotPolicy(bot, 1, 10, "scope", true)));
      var observer = new ApiObservations(directory, new JdbcHistory(db, false));
      var info = job("GET", "/v2/groups/g/info");
      observer.after(info, response(Map.of("owner_openid", "a", "owner_union_openid", "ua",
          "union_group_openid", "ug")), null);
      var fields = directory.find(group).orElseThrow().fields();
      assertEquals("ua", fields.get("owner_union_openid"));
      assertEquals("ug", fields.get("union_group_openid"));
      assertEquals("ug", db.jdbc.queryForObject(
          "SELECT union_id FROM astra_union_links WHERE identity_key=?", String.class, group.key()));
      observer.after(info, response(Map.of("owner_openid", "b")), null);
      fields = directory(db).find(group).orElseThrow().fields();
      assertEquals("b", fields.get("owner_openid"));
      assertFalse(fields.containsKey("owner_union_openid"));
      observer.after(info, response(Map.of()), null);
      assertFalse(directory.find(group).orElseThrow().fields().containsKey("owner_openid"));
      directory.observe(memberEvent("ADD", "a", 1));
      var role = normalize("GROUP_MEMBER_ROLE_CHANGE", Map.of("group_openid", "g",
          "member_openid", "a", "member_role", "admin", "timestamp", 3,
          "admin_permissions", List.of(Map.of("permission", "future"))));
      directory.observe(role);
      var incomplete = (NoticeEvent) normalize("GROUP_MEMBER_ROLE_CHANGE",
          Map.of("group_openid", "g", "id", "unrelated", "op_user", Map.of("id", "other")));
      assertNull(incomplete.memberChange().target());
      assertNull(incomplete.memberChange().operator());
      var relation = directory.relationships(chat, true, 0, 10).items().getFirst();
      assertEquals("admin", relation.fields().get("member_role"));
      assertFalse(directory.find(relation.member()).orElseThrow().fields().containsKey("admin_permissions"));
      directory.observe(memberEvent("REMOVE", "a", 3));
      for (var cache : List.of(directory, directory(db))) {
        cache.observe(role);
        assertFalse(cache.relationships(chat, true, 0, 10).items().getFirst().active());
      }
    }
  }

  @Test
  void permissionsPreserveUnknownAndMissingAuthorizations() {
    var state = BotGroupState.from("g", Map.of("admin_permissions", Arrays.asList(
        Map.of("permission", "remove_member", "group_authorized", true),
        Map.of("permission", "recall_others_message", "group_authorized", false),
        Map.of("permission", "at_all_members", "enabled", true),
        Map.of("permission", "future", "group_authorized", "true"),
        Map.of("permission", " "), null, "bad")), Instant.EPOCH);
    assertEquals(List.of(new BotPermissionItem("remove_member", true),
        new BotPermissionItem("recall_others_message", false),
        new BotPermissionItem("at_all_members", null), new BotPermissionItem("future", null)),
        state.adminPermissions());
    assertThrows(UnsupportedOperationException.class, state.adminPermissions()::clear);
    assertTrue(BotGroupState.from("g", Map.of("admin_permissions", 1), Instant.EPOCH)
        .adminPermissions().isEmpty());
    assertTrue(BotGroupState.from("g", Map.of(), Instant.EPOCH).adminPermissions().isEmpty());
  }

  @Test
  void settingNoticesAndLegacyReplayKeepEventIdentity() {
    for (String type : List.of("GROUP_BOT_PROACTIVE_MSG_CHANGE", "GROUP_BOT_RECV_SCOPE_CHANGE",
        "GROUP_BOT_PERMISSION_CHANGE", "GROUP_MEMBER_ROLE_CHANGE")) {
      var raw = new LinkedHashMap<String, Object>();
      raw.put("timestamp", 123);
      raw.put("group_openid", "g");
      raw.put("op_member_openid", "op");
      raw.put(type.equals("GROUP_MEMBER_ROLE_CHANGE") ? "member_openid" : "bot_openid", "self");
      raw.put("allow_proactive_msg", true);
      raw.put("previous_allow_proactive_msg", "false");
      raw.put("recv_msg_setting", "future");
      raw.put("previous_recv_msg_setting", "all");
      raw.put("member_role", "admin");
      raw.put("previous_member_role", "member");
      var permissions = Arrays.asList(null, 2,
          Map.of("permission", "future", "enabled", false, "group_authorized", true));
      raw.put("changes", permissions);
      raw.put("admin_permissions", permissions);
      var live = (NoticeEvent) normalize(type, raw);
      assertEquals(Instant.ofEpochSecond(123), live.data().occurredAt());
      if (!type.equals("GROUP_MEMBER_ROLE_CHANGE")) assertEquals("op", live.actor().value());
      switch (live.details()) {
        case NoticePayload.GroupBotProactiveMsgChange d -> {
          assertTrue(d.allowProactiveMsg());
          assertNull(d.previousAllowProactiveMsg());
        }
        case NoticePayload.GroupBotRecvScopeChange d -> assertEquals("future", d.recvMsgSetting());
        case NoticePayload.GroupBotPermissionChange d ->
            assertEquals(List.of(new BotPermissionChangeItem("future", false)), d.changes());
        case NoticePayload.GroupMemberRoleChange d -> {
          assertEquals(List.of(new BotPermissionItem("future", true)), d.adminPermissions());
          assertEquals(MemberChange.Kind.UPDATED, live.memberChange().kind());
          assertEquals("self", live.memberChange().target().identity().value());
          assertEquals("op", live.memberChange().operator().identity().value());
        }
        default -> fail(type);
      }
      assertEquals(live, codec.decode(codec.encode(live)));
      var old = new EventData("legacy", type, "outer", chat, null, Instant.EPOCH, raw);
      var replay = (NoticeEvent) codec.decode(codec.encode(new NoticeEvent(old, null, null)));
      assertEquals(old, replay.data());
      assertEquals(live.details(), replay.details());
      if (live.memberChange() != null) assertEquals(MemberChange.Kind.UPDATED, replay.memberChange().kind());
      raw.put("timestamp", Long.MAX_VALUE);
      assertDoesNotThrow(() -> normalize(type, raw));
    }
  }

  @Test
  void settingChangesFenceStateReadsIndependentlyOfMuteReads() {
    try (var db = database()) {
      var observer = new ApiObservations(directory(db), new JdbcHistory(db, false));
      var self = observer.botSelf(bot, new StubApi(call -> fail()));
      var result = response(Map.of("member_openid", "self"));
      for (String type : List.of("GROUP_BOT_PROACTIVE_MSG_CHANGE", "GROUP_BOT_RECV_SCOPE_CHANGE",
          "GROUP_BOT_PERMISSION_CHANGE")) {
        var state = job("GET", "/v2/groups/g/bot_state");
        var mute = job("GET", "/v2/groups/g/restrict_chat_setting");
        observer.before(state);
        observer.starting(state);
        observer.after(state, result, null);
        observer.observe(memberEvent("ROLE_CHANGE", "other", 1));
        assertTrue(self.cached().groups().containsKey("g"));
        observer.before(state);
        observer.starting(state);
        observer.before(mute);
        observer.starting(mute);
        var event = normalize(type, Map.of("group_openid", "g", "bot_openid", "self"));
        observer.observe(event);
        observer.starting(state);
        observer.after(state, result, null);
        assertTrue(self.cached().groups().isEmpty());
        observer.after(mute, response(Map.of("global_rule", Map.of("mode", type))), null);
        observer.observe(event);
        assertEquals(type, observer.cachedMuteSettings(bot, "g").orElseThrow().globalRule().mode());
        observer.before(state);
        observer.starting(state);
        observer.after(state, response(Map.of()), null);
        observer.observe(memberEvent("ROLE_CHANGE", "self", 2));
        assertTrue(self.cached().groups().isEmpty());
      }
      observer.observe(normalize("GROUP_DEL_ROBOT", Map.of("group_openid", "g")));
      var failed = job("GET", "/v2/groups/g/bot_state");
      observer.before(failed);
      observer.starting(failed);
      observer.observe(memberEvent("ROLE_CHANGE", "self", 1));
      observer.after(failed, null, failure("11253"));
      var retry = job("GET", "/v2/groups/g/bot_state");
      observer.before(retry);
      observer.starting(retry);
      observer.after(retry, result, null);
      assertTrue(self.cached().groups().containsKey("g"));
      for (String id : List.of("self", "", "other")) {
        observer.observe(normalize("GROUP_ADD_ROBOT", Map.of("group_openid", "g")));
        var read = job("GET", "/v2/groups/g/bot_state");
        observer.before(read);
        observer.starting(read);
        observer.observe(memberEvent("ROLE_CHANGE", "self", 1));
        observer.observe(memberEvent("ROLE_CHANGE", "another", 2));
        observer.after(read, response(id.isEmpty() ? Map.of() : Map.of("member_openid", id)), null);
        assertEquals(id.equals("other"), self.cached().groups().containsKey("g"));
      }
    }
  }

  @Test
  void timestampOverflowCannotInterruptDirectoryAndStateObservers() {
    try (var db = database()) {
      var directory = directory(db);
      var observer = new ApiObservations(directory, new JdbcHistory(db, false));
      var self = observer.botSelf(bot, new StubApi(call -> fail()));
      long maxSeconds = Long.MAX_VALUE / 1000;
      for (long seconds : List.of(1_800_000_000L, maxSeconds, maxSeconds + 1, 10_000_000_000_000_000L)) {
        var read = job("GET", "/v2/groups/g/bot_state");
        observer.before(read);
        observer.starting(read);
        observer.after(read, response(Map.of("member_openid", "self")), null);
        assertTrue(self.cached().groups().containsKey("g"));
        var before = Instant.now();
        var live = normalize("GROUP_BOT_PERMISSION_CHANGE",
            Map.of("timestamp", seconds, "group_openid", "g", "bot_openid", "self"));
        var event = codec.decode(codec.encode(live));
        var time = event.data().occurredAt();
        assertEquals(seconds, ((Number) event.data().raw().get("timestamp")).longValue());
        if (seconds <= maxSeconds) assertEquals(Instant.ofEpochSecond(seconds), time);
        else assertFalse(time.isBefore(before) || time.isAfter(Instant.now()));
        directory.observe(event);
        observer.observe(event);
        assertTrue(self.cached().groups().isEmpty());
      }
    }
  }

  @Test
  void roleChangeRequeriesUnidentifiedCachedStateWithoutAssumingTheTargetIsSelf() throws Exception {
    try (var db = database()) {
      var observer = new ApiObservations(directory(db), new JdbcHistory(db, false));
      var calls = new AtomicInteger();
      var self = observer.botSelf(bot, new StubApi(call -> {
        var read = job("GET", "/v2/groups/g/bot_state");
        observer.before(read);
        observer.starting(read);
        var result = calls.incrementAndGet() == 1
            ? response(Map.of("member_role", "member"))
            : response(Map.of("member_openid", "self", "member_role", "admin"));
        observer.after(read, result, null);
        return result;
      }));
      var mute = job("GET", "/v2/groups/g/restrict_chat_setting");
      observer.before(mute);
      observer.starting(mute);
      observer.after(mute, response(Map.of()), null);
      var snapshot = observer.cachedMuteSettings(bot, "g").orElseThrow();
      assertNull(await(self.groupState("g")).memberOpenid());
      assertEquals("member", await(self.groupState("g")).memberRole());
      assertEquals(1, calls.get());
      observer.observe(memberEvent("ROLE_CHANGE", "other", 1));
      assertTrue(self.cached().groups().isEmpty());
      assertEquals("admin", await(self.groupState("g")).memberRole());
      observer.observe(memberEvent("ROLE_CHANGE", "other", 2));
      assertEquals("self", await(self.groupState("g")).memberOpenid());
      assertEquals(2, calls.get());
      assertSame(snapshot, observer.cachedMuteSettings(bot, "g").orElseThrow());
    }
  }

  @Test
  void roleChangesRequireAnExplicitMatchingGroupForMembership() {
    try (var db = database()) {
      var directory = directory(db);
      for (Object id : Arrays.asList(null, " ", 123, "different")) {
        var raw = new LinkedHashMap<String, Object>();
        if (id != null) raw.put("group_openid", id);
        raw.put("member_openid", "member");
        raw.put("op_member_openid", "op");
        raw.put("member_role", "admin");
        var notice = (NoticeEvent) normalize("GROUP_MEMBER_ROLE_CHANGE", raw);
        assertInstanceOf(NoticePayload.GroupMemberRoleChange.class, notice.details());
        assertEquals(raw, notice.data().raw());
        if ("different".equals(id)) {
          var data = new EventData("key", "GROUP_MEMBER_ROLE_CHANGE", "", chat, null, Instant.EPOCH, raw);
          notice = new NoticeEvent(data, notice.memberChange(), notice.details());
        }
        directory.observe(notice);
        assertEquals(0, db.jdbc.queryForObject("SELECT COUNT(*) FROM astra_members", Integer.class));
      }
    }
  }

  @Test
  void ownerReplacementUsesGroupInfoTimeIndependentlyOfLastSeen() {
    try (var db = database()) {
      var directory = directory(db);
      directory.upsert(group, Map.of("group_info_updated_at", 2000L, "owner_openid", "B"),
          "API", Instant.ofEpochSecond(2), null, null, true);
      directory.upsert(group, Map.of("name", "group"), "notice", Instant.ofEpochSecond(4),
          null, null, true);
      directory.upsert(group, Map.of("group_info_updated_at", 1000L, "owner_openid", "A",
          "owner_union_openid", "UA"), "API", Instant.ofEpochSecond(1), null, null, true);
      for (var cache : List.of(directory, directory(db))) {
        var fields = cache.find(group).orElseThrow().fields();
        assertEquals("B", fields.get("owner_openid"));
        assertFalse(fields.containsKey("owner_union_openid"));
        assertEquals(2000L, ((Number) fields.get("group_info_updated_at")).longValue());
      }
      directory.upsert(group, Map.of("group_info_updated_at", 3000L, "owner_openid", "C"),
          "API", Instant.ofEpochSecond(3), null, null, true);
      var fields = directory(db).find(group).orElseThrow().fields();
      assertEquals("C", fields.get("owner_openid"));
      assertEquals(3000L, ((Number) fields.get("group_info_updated_at")).longValue());
    }
  }

  private JdbcDatabase database() {
    return new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve("data.db"), "", "");
  }

  private JdbcDirectory directory(JdbcDatabase db) {
    return new JdbcDirectory(db, List.of(new BotPolicy(bot, 1, 10, "", false)));
  }

  private Event normalize(String type, Map<String, Object> data) {
    return codec.normalize(bot, Map.of("t", type, "d", data));
  }

  private Event memberEvent(String action, String member, int timestamp) {
    return normalize(
        "GROUP_MEMBER_" + action,
        Map.of("group_openid", "g", "member_openid", member, "timestamp", timestamp));
  }

  private GroupJoinRequest request(Map<String, Object> fields) {
    var raw = new LinkedHashMap<>(fields);
    raw.put("group_openid", "g");
    raw.put("member_openid", "applicant");
    return ((RequestEvent) normalize("GROUP_JOIN_REQUEST", raw)).request();
  }

  private OutboundQueue.Job job(String method, String path) {
    return job(bot, method, path);
  }

  private OutboundQueue.Job job(BotId bot, String method, String path) {
    return new OutboundQueue.Job(
        UUID.randomUUID().toString(),
        bot,
        "plugin",
        method,
        path,
        Map.of(),
        Map.of(),
        null,
        null,
        Map.of(),
        Map.of(),
        0);
  }

  private static ApiResponse response(Map<String, Object> data) {
    return new ApiResponse(200, data, "");
  }

  private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
      throws java.io.IOException {
    try (exchange) {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  private static PlatformException failure(String code) {
    return new PlatformException("test failure", 400, code, "", true, null);
  }

  private static <T> T await(CompletionStage<T> stage) throws Exception {
    return stage.toCompletableFuture().get(8, TimeUnit.SECONDS);
  }

  private static <T> List<CompletionStage<T>> startConcurrent(
      java.util.function.Supplier<CompletionStage<T>> call) throws Exception {
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var started = new ArrayList<Future<CompletionStage<T>>>();
      for (int i = 0; i < 12; i++) started.add(workers.submit(call::get));
      var results = new ArrayList<CompletionStage<T>>();
      for (var task : started) results.add(task.get(8, TimeUnit.SECONDS));
      return results;
    }
  }

  private record Call(
      String operation,
      Map<String, String> path,
      Map<String, Object> query,
      Map<String, Object> body) {}

  private record StubApi(Function<Call, ApiResponse> handler) implements PlatformApi {
    public Map<String, ApiOperation> operations() {
      return Map.of();
    }

    public CompletionStage<ApiResponse> call(
        String operation,
        Map<String, String> path,
        Map<String, Object> query,
        Map<String, Object> body) {
      return CompletableFuture.completedFuture(
          handler.apply(new Call(operation, path, query, body)));
    }

    public CompletionStage<ApiResponse> raw(
        String method, String path, Map<String, Object> query, Map<String, Object> body) {
      throw new UnsupportedOperationException();
    }

    public CompletionStage<ApiResponse> multipart(
        String method, String path, Map<String, String> fields, Map<String, UploadFile> files) {
      throw new UnsupportedOperationException();
    }

    public CompletionStage<ApiResponse> uploadPart(
        String url, byte[] bytes, Map<String, String> headers) {
      throw new UnsupportedOperationException();
    }
  }
}
