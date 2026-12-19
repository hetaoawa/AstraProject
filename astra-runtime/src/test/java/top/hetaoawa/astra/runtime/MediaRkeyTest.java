package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.api.MessageContent.*;
import top.hetaoawa.astra.core.*;
import top.hetaoawa.astra.qq.*;
import top.hetaoawa.astra.storage.*;

@SuppressWarnings("removal")
class MediaRkeyTest {
  static final String HOST = "multimedia.nt.qq.com.cn",
      BASE = "https://" + HOST + "/download?appid=1407&rkey=",
      OLD = BASE + "old",
      NEW = BASE + "new";
  static final BotId BOT = new BotId("11111111", "production");
  static final Duration TTL = Duration.ofHours(1);
  static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  @TempDir Path temp;

  static class TestClock extends Clock {
    Instant now = NOW;
    int reads;

    public Instant instant() {
      reads++;
      return now;
    }

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }
  }

  TestClock clock = new TestClock();
  MediaRkeyCache cache = new MediaRkeyCache(clock);

  @Test
  void boundaries() {
    for (String prefix :
        List.of(
            "HtTpS://" + HOST + ":443",
            "http://" + HOST + ":80",
            "//" + HOST.toUpperCase(Locale.ROOT))) {
      String url = prefix + "/download?appid=1407&x=a+%2B&fileid=x%aa&rkey=a+%20=&spec=3#rkey=keep";
      assertEquals("a+%20=", MediaRkey.extract(url).rkey());
      assertEquals(url.replace("a+%20=", "x$+%2F"), MediaRkey.replace(url, groupSnapshot("x$+%2F")));
    }
    for (String bad :
        List.of(
            "ftp://" + HOST + "/download?rkey=a",
            OLD.replace(HOST, "other.com"),
            OLD.replace(HOST, HOST + ".evil"),
            OLD.replace(HOST, "user@" + HOST),
            OLD.replace(HOST, HOST + ":80"),
            OLD.replace("https:", "").replace(HOST, HOST + ":443"),
            OLD.replace("download", "download/"),
            BASE,
            OLD + "&rkey=b",
            OLD + "&rkey",
            OLD.replace("rkey", "key"),
            OLD + "?",
            OLD + " ",
            OLD + "%",
            OLD + "'")) {
      assertNull(MediaRkey.extract(bad));
      assertSame(bad, MediaRkey.replace(bad, groupSnapshot("new")));
    }
    for (String bad : List.of("", "a b", "a&b", "x#", "x?", "x'", "x\"", "x\n", "%xx"))
      assertSame(OLD, MediaRkey.replace(OLD, groupSnapshot(bad)));
  }

  static MediaRkeyCache.Snapshot groupSnapshot(String key) {
    return new MediaRkeyCache.Snapshot(null, new MediaRkeyCache.Entry(key, NOW));
  }

  static final String PRIVATE = BASE.replace("1407", "1406");

  static MessageEvent privateEvent(Instant at) {
    return input(BOT, "private", at,
        Map.of("attachments", List.of(Map.of("url", PRIVATE + "private"))));
  }

  @Test
  void isolatedProjection() {
    var mixed = input(BOT, "mixed", NOW, Map.of("attachments",
        List.of(Map.of("url", OLD), Map.of("url", PRIVATE + "old")))).message();
    cache.observe(privateEvent(NOW.minusSeconds(1)));
    assertNull(cache.latestGroup());
    assertUrls(mixed, NOW.minusSeconds(2), OLD, PRIVATE + "private");
    cache.observe(event("new", NOW.plusSeconds(1)));
    assertUrls(mixed, NOW, NEW, PRIVATE + "old");
    assertUrls(mixed, NOW.minusSeconds(2), NEW, PRIVATE + "private");
    cache = new MediaRkeyCache(clock);
    cache.observe(event("new", NOW));
    assertUrls(mixed, NOW, NEW, PRIVATE + "old");
  }

  void assertUrls(Message mixed, Instant at, String group, String direct) {
    var projected = new MediaRkeyProjector(cache.snapshot()).project(row(mixed, at));
    assertEquals(List.of(group, direct),
        projected.message().content().attachments().stream().map(Attachment::url).toList());
  }

  @Test
  void mergedScopes() {
    var attachments = input(BOT, "both", NOW, Map.of("attachments",
        List.of(Map.of("url", NEW), Map.of("url", PRIVATE + "private"))))
        .message().content().attachments();
    var node = new Element(null, null, null, "", attachments, null, List.of(), null, Map.of());
    var merged = new Merged(List.of(node), null, "");
    cache.observeHistorical(message(content(null, null, null, merged, null)), NOW);
    assertEquals("new", cache.latestGroup());
    assertEquals("private", cache.latestPrivate());
    var mixed = input(BOT, "mixed", NOW, Map.of("attachments",
        List.of(Map.of("url", OLD), Map.of("url", PRIVATE + "old")))).message();
    assertUrls(mixed, NOW, NEW, PRIVATE + "private");
  }

  @Test
  void invalidScope() {
    for (var prefix : List.of("", "appid=&", "appid=1406&appid=1407&", "appid=1408&",
        "appid=1407&appid=1407&", "appid=9999&")) {
      var url = OLD.replace("appid=1407&", prefix);
      assertNull(MediaRkey.extract(url));
      assertSame(url, MediaRkey.replace(url, groupSnapshot("new")));
      cache.observe(input(BOT, "bad", NOW, Map.of("attachments", List.of(Map.of("url", url)))));
      assertTrue(cache.snapshot().empty());
    }
  }

  @Test
  void encodedReservedNames() {
    for (String query : List.of("%61ppid=1406&appid=1407&rkey=x", "appid=1407&%72key=y&rkey=x")) {
      String url = "https://" + HOST + "/download?" + query;
      assertNull(MediaRkey.extract(url));
      assertSame(url, MediaRkey.replace(url, groupSnapshot("new")));
      cache.observe(input(BOT, "bad", NOW, Map.of("attachments", List.of(Map.of("url", url)))));
      assertTrue(cache.snapshot().empty());
    }
    String suffix = "&%66ileid=a+%2B%26";
    assertEquals(NEW + suffix, MediaRkey.replace(OLD + suffix, groupSnapshot("new")));
  }

  @Test
  void firstUrlFieldOnly() {
    String reverse = "[附件1] URL:" + OLD + " 文件名:" + OLD;
    assertEquals("[附件1] URL:" + NEW + " 文件名:" + OLD, projectedAttachment(OLD, reverse).raw());
    String fullWidth = "URL：  " + OLD + "\t大小：1";
    assertEquals("URL：  " + NEW + "\t大小：1", projectedAttachment(OLD, fullWidth).raw());
    String filename = "文件名:" + OLD;
    assertSame(filename, projectedAttachment(OLD, filename).raw());
    String duplicate = "URL:" + OLD + " URL:" + OLD + "2";
    assertEquals("URL:" + NEW + " URL:" + OLD + "2", projectedAttachment(OLD, duplicate).raw());
    String mismatch = "URL:" + OLD + "2 URL:" + OLD;
    assertSame(mismatch, projectedAttachment(OLD, mismatch).raw());
  }

  @Test
  void identicalFilename() {
    var a = projectedAttachment(OLD, "文件名:" + OLD + " URL:" + OLD);
    assertEquals("文件名:" + OLD + " URL:" + NEW, a.raw());
  }

  static Map<String, Object> packet(String key, Instant time) {
    return Map.of(
        "op",
        0,
        "s",
        1,
        "id",
        "event" + key,
        "t",
        "GROUP_MESSAGE_CREATE",
        "d",
        Map.of(
            "id",
            key,
            "msg_idx",
            "REFIDX_" + key,
            "timestamp",
            time.toString(),
            "group_openid",
            "group",
            "author",
            Map.of("member_openid", "user"),
            "attachments",
            List.of(Map.of("url", BASE + key, "voice_wav_url", BASE + key))));
  }

  static MessageEvent event(String key, Instant time) {
    return (MessageEvent) new QqEventCodec().normalize(BOT, packet(key, time));
  }

  @Test
  void expiryAndOrdering() {
    cache.observe(event("late", NOW.minus(TTL)));
    assertNull(cache.snapshot().groupEntry());
    cache.observe(event("new", NOW.plusSeconds(300)));
    cache.observe(event("old", NOW.minusSeconds(1)));
    assertEquals(NOW, cache.snapshot().groupEntry().effectiveTime());
    clock.now = NOW.plus(TTL).minusSeconds(1);
    assertEquals("new", cache.latestGroup());
    clock.now = NOW.plus(TTL);
    assertNull(cache.snapshot().groupEntry());
    clock.now = clock.now.plusSeconds(1);
    assertNull(cache.snapshot().groupEntry());
  }

  static Object field(Object target, String name) throws Exception {
    var f = target.getClass().getDeclaredField(name);
    f.setAccessible(true);
    return f.get(target);
  }

  static PluginContext context(AstraRuntime rt, BotId bot) throws Exception {
    return ((ContextFactory) field(rt, "contexts")).create("test", bot);
  }

  AstraConfig config(boolean history) {
    Map<String, Object> p = new HashMap<>();
    p.put("astra.database.url", "jdbc:sqlite:" + temp.resolve("db"));
    p.put("astra.lock-file", temp.resolve("lock").toString());
    p.put("astra.plugins.directory", temp.resolve("plugins").toString());
    p.put("astra.redis.enabled", false);
    p.put("astra.history.enabled", history);
    p.put("astra.event-archive.enabled", history);
    for (int i = 0; i < 2; i++) {
      String prefix = "astra.bots[" + i + "].";
      p.put(prefix + "app-id", i == 0 ? "11111111" : "22222222");
      p.put(prefix + "secret", "DG5g3B4j9X2KOErG");
      p.put(prefix + "api-base", "http://127.0.0.1:1");
    }
    if (!history) p.put("astra.bots[1].transport", "WEBSOCKET");
    return new Binder(new MapConfigurationPropertySource(p))
        .bind("astra", Bindable.of(AstraConfig.class))
        .get();
  }

  @Test
  void privateIngress() throws Exception {
    var rt = new AstraRuntime(config(false));
    try {
      var api = context(rt, BOT).api();
      rt.receive(privateEvent(Instant.now()));
      assertEquals("private", api.latestPrivateRkey());
      assertNull(api.latestGroupRkey());
    } finally {
      rt.destroy();
    }
  }

  @Test
  void liveIngress() throws Exception {
    var config = config(false);
    var rt = new AstraRuntime(config);
    try {
      var other = new BotId("22222222", "production");
      var api = context(rt, other).api();
      assertNull(api.latestGroupRkey());
      var msg = event("ignored", Instant.now());
      rt.receive(new MessageRecallEvent(msg.data(), "id", "", msg.message(), null));
      assertNull(api.latestGroupRkey());
      var request = new MockHttpServletRequest();
      String ts = String.valueOf(Instant.now().getEpochSecond());
      String body = QqJson.write(packet("web", Instant.now().minusSeconds(5)));
      request.setContent(body.getBytes(StandardCharsets.UTF_8));
      request.addHeader("X-Bot-Appid", "11111111");
      request.addHeader("X-Signature-Timestamp", ts);
      request.addHeader(
          "X-Signature-Ed25519",
          new WebhookSignature(config.bots().getFirst().secret()).sign(ts, body));
      assertEquals(
          200,
          new WebhookController(rt)
              .receive("production", "11111111", request)
              .getStatusCode()
              .value());
      assertEquals("web", api.latestGroupRkey());
      assertNull(api.latestPrivateRkey());
      // Feed the runtime's Gateway dispatch handler directly without a QQ login.
      var gateway = ((List<?>) field(rt, "gateways")).getFirst();
      var connection = ((List<?>) field(gateway, "connections")).getFirst();
      var receive = connection.getClass().getDeclaredMethod("receive", Map.class);
      receive.setAccessible(true);
      receive.invoke(connection, packet("gateway", Instant.now()));
      assertEquals("gateway", context(rt, BOT).api().latestGroupRkey());
      rt.registry().enabled("test", other, false);
      assertThrows(IllegalStateException.class, api::latestGroupRkey);
      assertThrows(IllegalStateException.class, api::latestPrivateRkey);
    } finally {
      rt.destroy();
    }
  }

  @Test
  void restartAndHistory() throws Exception {
    var config = config(true);
    var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    var rt = new AstraRuntime(config);
    try {
      var db = (JdbcHistory) field(rt, "history");
      db.save(event("outside", now.minusSeconds(3700)), false);
      db.save(event("outgoing", now), true);
      cache = new MediaRkeyCache(Clock.fixed(now, ZoneOffset.UTC));
      cache.warm(db, List.of(BOT));
      assertNull(cache.snapshot().groupEntry());
      db.save(event("first", now.minusSeconds(90)), false);
      db.save(event("old", now.minusSeconds(80)), false);
      db.save(event("new", now.minusSeconds(70)), false);
      rt.capturePacket(BOT, "WEBHOOK", QqJson.write(packet("old", now.minusSeconds(80))));
    } finally {
      rt.destroy();
    }
    rt = new AstraRuntime(config);
    try {
      var ctx = context(rt, BOT);
      assertEquals("new", ctx.api().latestGroupRkey());
      assertEquals(
          now.minusSeconds(70),
          ((MediaRkeyCache) field(rt, "rkeyCache")).snapshot().groupEntry().effectiveTime());
      var chat = event("old", now).chat();
      var h = ctx.history();
      assertNew(h.find(chat, "old", null).orElseThrow());
      assertNew(h.findByIndex(chat, "REFIDX_old").orElseThrow());
      assertNew(h.findByIndex(BOT, chat, "REFIDX_old").orElseThrow());
      assertNew(
          h.findReference(
                  chat,
                  new Reference(
                      MessageIndex.observed("REFIDX_old", ""), "old", null, "", List.of(), ""))
              .orElseThrow());
      var c =
          h.context(
                  new History.ContextQuery(
                      chat, "old", null, null, 1, 1, History.Direction.INBOUND))
              .orElseThrow();
      assertNew(c.anchor());
      assertNew(c.before().getFirst());
      assertNew(c.after().getFirst());
      var page =
          h.search(
              new History.Query(
                  BOT, chat, null, null, null, null, History.Direction.INBOUND, 0, 3));
      assertTrue(page.hasMore());
      page.items().forEach(MediaRkeyTest::assertNew);
      var db = (JdbcHistory) field(rt, "history");
      assertEquals(OLD, url(db.find(chat, "old", null).orElseThrow()));
      assertTrue(
          ctx.eventArchive()
              .search(new EventArchive.Query(BOT, null, null, null, 0, 10))
              .items()
              .getFirst()
              .rawPacket()
              .contains(OLD));
      clock.now = now;
      cache = new MediaRkeyCache(clock);
      cache.warm(db, List.of(BOT));
      var view = new MediaRkeyHistory(db, cache);
      clock.now = now.plus(TTL).minusSeconds(70).minusNanos(1);
      clock.reads = 0;
      var many =
          view.search(
              new History.Query(
                  BOT, chat, null, null, null, null, History.Direction.INBOUND, 0, 3));
      assertEquals(1, clock.reads);
      many.items().forEach(MediaRkeyTest::assertNew);
      clock.reads = 0;
      view.context(
              new History.ContextQuery(chat, "old", null, null, 1, 1, History.Direction.INBOUND))
          .orElseThrow();
      assertEquals(1, clock.reads);
      assertNew(view.find(chat, "old", null).orElseThrow());
      clock.now = now.plus(TTL).minusSeconds(70);
      assertEquals(OLD, url(view.find(chat, "old", null).orElseThrow()));
    } finally {
      rt.destroy();
    }
  }

  static String url(History.MessageRecord row) {
    return row.message().content().attachments().getFirst().url();
  }

  static void assertNew(History.MessageRecord row) {
    assertEquals(NEW, url(row));
  }

  static Message message(MessageContent c) {
    return new Message(
        "id",
        "idx",
        OLD,
        List.of(new Message.Segment("image", Map.of("url", OLD))),
        true,
        Map.of("attachments", List.of(Map.of("url", OLD))),
        c);
  }

  static MessageContent content(
      List<Attachment> top,
      List<Element> elements,
      Reference reference,
      Merged merged,
      Parallel parallel) {
    var raw = Map.<String, Object>of("url", OLD);
    return new MessageContent(
        null,
        null,
        null,
        top,
        new Ark(OLD, null, null, raw, raw),
        elements,
        reference,
        merged,
        null,
        parallel,
        new Metadata(null, null, null, null, null, null, null, null, null, null, null, raw),
        List.of(new Embed(OLD, null, new Thumbnail(OLD, raw), List.of(), raw)),
        null);
  }

  @Test
  void trustedSourcesAndDeepCopy() {
    var raw = Map.<String, Object>of("url", OLD, "voice_wav_url", OLD);
    var a = new Attachment(OLD, "a", 1, 1, 1L, "image/png", OLD, null, raw);
    var fa = new FormattedAttachment(1, "图片", "a", null, null, OLD, "URL:" + OLD);
    var child = new FormattedEntry(1, "", "sender", "图片", false, List.of(), List.of(fa), OLD, true);
    var parent =
        new FormattedEntry(1, "", "sender", "图片", true, List.of(child), List.of(), OLD, true);
    var body = new FormattedBody(OLD, "title", List.of(parent), true);
    var leaf = new Element(null, null, null, "", List.of(a), null, List.of(), null, raw);
    var node = new Element(null, null, null, OLD, List.of(), null, List.of(leaf), body, raw);
    var elements = List.of(node);
    var ref = new Reference(null, "id", false, "reply", elements, OLD);
    var merged = new Merged(List.of(), body, OLD);
    var parallel = new Parallel(elements, raw);
    cache.observeHistorical(message(content(null, elements, ref, null, null)), NOW);
    assertNull(cache.snapshot().groupEntry());
    for (var source :
        List.of(
            content(null, elements, null, null, null),
            content(null, null, null, null, parallel),
            content(null, null, null, merged, null),
            content(null, null, null, new Merged(elements, null, ""), null),
            content(
                List.of(new Attachment(null, null, null, null, null, null, OLD, null, null)),
                null,
                null,
                null,
                null))) {
      var nested = new MediaRkeyCache(clock);
      nested.observeHistorical(message(source), NOW);
      assertEquals("old", nested.latestGroup());
    }
    cache.observeHistorical(
        message(
            content(
                event("new", NOW).message().content().attachments(),
                elements,
                null,
                merged,
                parallel)),
        NOW);
    assertEquals("new", cache.latestGroup());
    var m = message(content(List.of(a), elements, ref, new Merged(elements, body, OLD), parallel));
    var p = new MediaRkeyProjector(cache.snapshot());
    var newer = row(m, NOW.plusSeconds(1));
    assertSame(newer, p.project(newer));
    var projected = p.project(row(m, NOW));
    var result = projected.message();
    var c = result.content();
    assertEquals(OLD, result.text());
    assertEquals(Map.of("attachments", List.of(Map.of("url", NEW))), result.raw());
    var att = c.attachments().getFirst();
    assertEquals(NEW, att.url());
    assertEquals(NEW, att.voiceWavUrl());
    assertEquals(NEW, att.raw().get("url"));
    assertEquals(NEW, InboundAttachment.from(att).voiceWavUrl().toString());
    assertEquals(NEW, InboundAttachment.from(att).url().toString());
    assertEquals(NEW, InboundAttachment.from(result.segments().getFirst()).url().toString());
    for (var list :
        List.of(
            c.elements(),
            c.parallel().msgNodes(),
            c.merged().elements(),
            c.reference().elements())) {
      var e = list.getFirst();
      assertEquals(OLD, e.content());
      assertEquals(NEW, e.raw().get("url"));
      assertEquals(OLD, e.formatted().original());
      assertEquals(NEW, e.elements().getFirst().attachments().getFirst().url());
    }
    assertEquals(NEW, c.parallel().raw().get("url"));
    assertEquals(NEW, c.metadata().raw().get("url"));
    assertEquals(OLD, c.reference().formattedBody());
    assertEquals(OLD, c.merged().originalBody());
    var entry = c.merged().formatted().entries().getFirst().related().getFirst();
    assertEquals(OLD, entry.original());
    assertEquals(NEW, entry.attachments().getFirst().url());
    assertEquals("URL:" + NEW, entry.attachments().getFirst().raw());
    assertEquals(m.displayText(), result.displayText());
    assertFalse(result.displayText().contains(HOST));
    assertFalse(result.preview(500).text().contains(HOST));
    assertEquals(OLD, m.content().attachments().getFirst().raw().get("url"));
    assertEquals(OLD, m.segments().getFirst().data().get("url"));
  }

  static History.MessageRecord row(Message m, Instant at) {
    return new History.MessageRecord(
        null,
        null,
        m,
        at,
        false,
        true,
        NOW,
        "state",
        "key",
        Set.of(History.RecallSource.API_SUCCESS));
  }

  static MessageEvent input(BotId bot, String id, Instant at, Map<String, Object> fields) {
    var packet = new LinkedHashMap<>(packet(id, at));
    var data = new LinkedHashMap<>(QqJson.object(packet.get("d")));
    data.remove("attachments");
    data.putAll(fields);
    packet.put("d", data);
    return (MessageEvent) new QqEventCodec().normalize(bot, QqJson.map(QqJson.write(packet)));
  }

  @Test
  void quotedPacketsAndPagedWarmup() throws Exception {
    var rt = new AstraRuntime(config(true));
    try {
      var db = (JdbcHistory) field(rt, "history");
      var leaf = Map.of("attachments", List.of(Map.of("url", OLD)));
      var parallel =
          input(
              BOT,
              "quote",
              NOW,
              Map.of(
                  "message_type",
                  101,
                  "message_reference",
                  Map.of("message_id", "quoted"),
                  "msg_elements",
                  List.of(leaf)));
      var nested =
          input(
              BOT,
              "nested",
              NOW,
              Map.of(
                  "msg_elements",
                  List.of(
                      Map.of(
                          "msg_elements",
                          List.of(Map.of("message_type", 103, "msg_elements", List.of(leaf)))))));
      var pc = parallel.message().content();
      assertSame(pc.reference().elements().getFirst(), pc.parallel().msgNodes().getFirst());
      assertEquals(OLD, pc.elements().getFirst().attachments().getFirst().url());
      assertEquals(
          103,
          nested.message().content().elements().getFirst().elements().getFirst().messageType());
      cache.observe(event("new", NOW.minusSeconds(100)));
      for (var packet : List.of(parallel, nested)) {
        cache.observe(packet);
        db.save(packet, false);
        assertEquals("new", cache.latestGroup());
      }
      cache.warm(db, List.of(BOT));
      assertEquals("new", cache.latestGroup());
      var second = new BotId("22222222", "production");
      db.save(
          (MessageEvent)
              new QqEventCodec().normalize(second, packet("second", NOW.minusSeconds(90))),
          false);
      var fresh = new MediaRkeyCache(clock);
      fresh.warm(db, List.of(BOT, second));
      assertEquals("second", fresh.latestGroup());
      for (int i = 0; i < 48; i++)
        db.save(
            input(BOT, "plain" + i, NOW.minusSeconds(i + 1), Map.of("content", "plain")), false);
      db.save(event("page2", NOW.minusSeconds(70)), false);
      db.save(privateEvent(NOW.minusSeconds(80)), false);
      for (var bots : List.of(List.of(BOT, second), List.of(second, BOT))) {
        fresh = new MediaRkeyCache(clock);
        fresh.warm(db, bots);
        assertEquals("page2", fresh.latestGroup());
        assertEquals("private", fresh.latestPrivate());
      }
      clock.now = NOW.plus(TTL).minusSeconds(80);
      assertNull(fresh.latestPrivate());
      assertEquals("page2", fresh.latestGroup());
      clock.now = clock.now.plusSeconds(10);
      assertNull(fresh.latestGroup());
    } finally {
      rt.destroy();
    }
  }

  @Test
  void nestedFormattedAndDepth() {
    var fa = new FormattedAttachment(1, "图片", "x", null, null, OLD, "URL:" + OLD + "。");
    var entry = new FormattedEntry(1, OLD, null, null, false, List.of(), List.of(fa), OLD, true);
    var body = new FormattedBody(OLD, "", List.of(entry), true);
    var projector = new MediaRkeyProjector(groupSnapshot("new"));
    for (int depth : List.of(63, 64, 65)) {
      Element node = new Element(null, null, 102, OLD, List.of(), null, List.of(), body, Map.of());
      for (int i = 0; i < depth; i++)
        node = new Element(null, null, null, "", List.of(), null, List.of(node), null, Map.of());
      var m = message(content(null, List.of(node), null, null, null));
      var fresh = new MediaRkeyCache(clock);
      fresh.observeHistorical(m, NOW);
      if (depth <= 64) assertEquals("old", fresh.latestGroup());
      else assertNull(fresh.snapshot().groupEntry());
      var current = projector.project(row(m, NOW)).message().content().elements().getFirst();
      for (int i = 0; i < depth; i++) current = current.elements().getFirst();
      var projected = current.formatted().entries().getFirst();
      assertEquals(OLD, projected.content());
      assertEquals(OLD, projected.original());
      var attachment = projected.attachments().getFirst();
      assertEquals(depth <= 64 ? NEW : OLD, attachment.url());
      assertEquals("URL:" + OLD + "。", attachment.raw());
      assertFalse(attachment.displayText().contains(HOST));
    }
  }

  @Test
  void displayAndPreviewStayOriginal() {
    var element =
        new Element(
            null, null, null, OLD, List.of(), null, List.of(), null, Map.of("content", OLD));
    var nodes = List.of(element);
    var incomplete = new FormattedBody(OLD, "", List.of(), false);
    var projector = new MediaRkeyProjector(groupSnapshot("new"));
    var unrelated =
        new Message(
            "id",
            "",
            OLD,
            List.of(new Message.Segment("ark_data", Map.of("url", OLD))),
            false,
            Map.of("embeds", List.of(Map.of("url", OLD))),
            null);
    assertSame(unrelated, projector.project(row(unrelated, NOW)).message());
    for (var c :
        Arrays.asList(
            null,
            content(null, null, null, null, new Parallel(nodes, Map.of())),
            content(null, null, null, new Merged(List.of(), incomplete, OLD), null),
            content(null, nodes, new Reference(null, "id", false, OLD, nodes, OLD), null, null))) {
      var m =
          new Message(
              "id",
              "",
              OLD,
              List.of(),
              false,
              Map.of("content", OLD, "text", OLD, "attachments", List.of(Map.of("url", OLD))),
              c);
      var result = projector.project(row(m, NOW)).message();
      assertEquals(m.displayText(), result.displayText());
      for (int limit : List.of(0, 20, OLD.length() - 1, 500))
        assertEquals(m.preview(limit), result.preview(limit));
      assertEquals(OLD, result.raw().get("content"));
      assertEquals(OLD, result.raw().get("text"));
      assertEquals(List.of(Map.of("url", NEW)), result.raw().get("attachments"));
      if (c != null && c.reference() != null) {
        assertEquals(OLD, result.content().reference().replyText());
        assertEquals(OLD, result.content().reference().formattedBody());
      }
    }
  }

  private static FormattedAttachment projectedAttachment(String url, String raw) {
    var a = new FormattedAttachment(1, "图片", "x", null, null, url, raw);
    var entry = new FormattedEntry(1, "", null, null, false, List.of(), List.of(a), "", true);
    var body = new FormattedBody("", "", List.of(entry), true);
    var m = message(content(null, null, null, new Merged(List.of(), body, ""), null));
    var projector = new MediaRkeyProjector(groupSnapshot("new"));
    return projector
        .project(row(m, NOW))
        .message()
        .content()
        .merged()
        .formatted()
        .entries()
        .getFirst()
        .attachments()
        .getFirst();
  }

  @Test
  void invalidAttachmentNeverRewritesRaw() {
    for (String suffix : List.of(")x&rkey=b", ")&rkey=b", "]x&rkey=b")) {
      String url = OLD + suffix, raw = "URL:" + url;
      var a = projectedAttachment(url, raw);
      assertEquals(url, a.url());
      assertSame(raw, a.raw());
    }
    for (String url : Arrays.asList(null, NEW, "https://other.invalid/")) {
      var a = projectedAttachment(url, OLD);
      assertEquals(url, a.url());
      assertSame(OLD, a.raw());
    }
  }

  @Test
  void interiorParenthesisBelongsToKey() {
    for (String suffix : List.of(")x", "(x)", "(x)y")) {
      String url = OLD + suffix, raw = "URL:" + url;
      var a = projectedAttachment(url, raw);
      assertEquals(NEW, a.url());
      assertEquals("URL:" + NEW, a.raw());
    }
  }

  @Test
  void attachmentUsesFullUnicodeUrl() {
    String url = OLD.replace("?", "?fileid=中文&");
    String expected = NEW.replace("?", "?fileid=中文&");
    var a = projectedAttachment(url, "文件名:" + OLD + " URL:" + url + "。");
    assertEquals(expected, a.url());
    assertEquals("文件名:" + OLD + " URL:" + url + "。", a.raw());
    assertNull(projectedAttachment(url, null).raw());
  }
}
