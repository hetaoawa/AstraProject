package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static top.hetaoawa.astra.api.MessageContent.SenderEvidenceKind.*;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.hetaoawa.astra.api.BotId;
import top.hetaoawa.astra.api.ChatRef;
import top.hetaoawa.astra.api.HistoryDisabledException;
import top.hetaoawa.astra.api.Message;
import top.hetaoawa.astra.api.MessageEvent;
import top.hetaoawa.astra.api.MessageIndex;
import top.hetaoawa.astra.api.Scene;
import top.hetaoawa.astra.qq.QqEventCodec;
import top.hetaoawa.astra.storage.JdbcDatabase;
import top.hetaoawa.astra.storage.JdbcHistory;
import top.hetaoawa.astra.storage.ScopedHistory;

class MessageProjectionAndMentionsTest {
  private static final QqEventCodec CODEC = new QqEventCodec();
  private static final BotId BOT = new BotId("app", "production");
  private static final String GROUP_MESSAGE = "GROUP_MESSAGE_CREATE";

  @TempDir Path temp;

  @Test
  void projectsAll82NodesFromA32748UnitRawHistory() {
    String body = largeHistory();
    var event = group(Map.of("message_type", 102, "content", body));
    var message = event.message();
    assertEquals(32_748, body.length());
    assertEquals(82, message.content().merged().formatted().entries().size());

    var preview = message.preview(32_000);
    assertTrue(preview.parsedComplete());
    assertFalse(preview.truncated());
    assertEquals(message.displayText(), preview.text());
    assertEquals(preview.text().length(), preview.originalLength());
    assertEquals(preview.originalLength(), preview.previewLength());
    assertEquals(82, preview.text().lines().count());
    assertTrue(preview.text().endsWith("82. 用户82: [图片: photo82.jpg]"));
    assertFalse(preview.text().contains("https://"));

    var shortPreview = message.preview(32);
    assertTrue(shortPreview.parsedComplete());
    assertTrue(shortPreview.truncated());
    assertEquals(preview.originalLength(), shortPreview.originalLength());
    assertEquals(32, shortPreview.previewLength());
    assertEquals(preview.text().substring(0, 29) + "...", shortPreview.text());
    assertEquals(body, message.text());
    String encoded = CODEC.encodeMessage(event.chat(), event.key(), message, false);
    assertTrue(encoded.contains("\"_astra_v\":2"));
    var decoded = CODEC.decodeMessage(event.chat(), event.key(), encoded);
    assertEquals(message, decoded);
    assertEquals(shortPreview, decoded.preview(32));
  }

  @Test
  void enforcesExactUtf16BudgetsWithoutSplittingEmoji() {
    var raw = new Message("m", "", "ABC😀tail", List.of(), false, Map.of());
    assertEquals(new Message.Preview("ABC😀tail", 9, 9, false, false), raw.preview(9));
    assertEquals(new Message.Preview("ABC😀...", 9, 8, true, false), raw.preview(8));
    assertEquals(new Message.Preview("ABC...", 9, 6, true, false), raw.preview(7));
    assertEquals(new Message.Preview("..", 9, 2, true, false), raw.preview(2));
    assertEquals(new Message.Preview("", 9, 0, true, false), raw.preview(0));
    assertThrows(IllegalArgumentException.class, () -> raw.preview(-1));
    var empty = new Message("empty", "", "", List.of(), false, Map.of());
    assertEquals(new Message.Preview("", 0, 0, false, false), empty.preview(0));
  }

  @Test
  void fallsBackToReceivedTextWhenHistoryFormatIsMissingOrIncomplete() {
    for (String body : List.of("opaque reply body", "[聊天记录]\n=== 消息 2 ===\n[发送者] 用户1")) {
      var message = group(Map.of("message_type", 102, "content", body)).message();
      assertEquals(
          new Message.Preview(body, body.length(), body.length(), false, false),
          message.preview(body.length()));
      assertEquals(
          new Message.Preview(body.substring(0, 3) + "...", body.length(), 6, true, false),
          message.preview(6));
    }
  }

  @Test
  void previewsStructuredNodesAndUsesRawTextWhenANestedHistoryIsIncomplete() {
    var structured =
        group(
                Map.of(
                    "message_type",
                    102,
                    "content",
                    "outer raw body",
                    "msg_elements",
                    List.of(Map.of("content", "ABC😀tail"))))
            .message();
    assertEquals(new Message.Preview("ABC...", 9, 6, true, true), structured.preview(7));
    var incomplete =
        group(
                Map.of(
                    "message_type",
                    102,
                    "content",
                    "outer raw body",
                    "msg_elements",
                    List.of(Map.of("content", "opaque nested record", "message_type", 102))))
            .message();
    assertEquals(new Message.Preview("outer...", 14, 8, true, false), incomplete.preview(8));
    var malformed =
        group(
                Map.of(
                    "message_type",
                    102,
                    "content",
                    "outer raw body",
                    "msg_elements",
                    List.of("not a node")))
            .message();
    assertEquals(incomplete.preview(8), malformed.preview(8));
  }

  @Test
  void exposesGroupNodeAuthorEvidenceWithoutPromotingGenericIdsOrOuterAuthors() {
    var message =
        group(
                Map.of(
                    "message_type",
                    102,
                    "author",
                    Map.of("member_openid", "outer-id"),
                    "msg_elements",
                    List.of(
                        Map.of(
                            "author",
                            Map.of("member_openid", "node-id", "member_nickname", "Alice")),
                        Map.of("author", Map.of("id", "legacy", "username", "Bob")),
                        Map.of("author", Map.of("user_openid", "other-scope", "username", "Carol")),
                        Map.of("author", Map.of("id", "id-only")),
                        Map.of("content", "anonymous"))))
            .message();
    var elements = message.content().elements();
    var explicit = elements.get(0).senderEvidence();
    assertEquals(SCENE_OPENID, explicit.kind());
    assertEquals("node-id", explicit.identity().value());
    assertEquals("member_openid", explicit.identity().kind());
    assertEquals("Alice", explicit.displayName());

    assertEquals("legacy", elements.get(1).author().identity().value());
    assertEquals("member_openid", elements.get(1).author().identity().kind());
    assertEquals(STRUCTURED_DISPLAY, elements.get(1).senderEvidence().kind());
    assertNull(elements.get(1).senderEvidence().identity());
    assertEquals("Bob", elements.get(1).senderEvidence().displayName());
    assertEquals(STRUCTURED_DISPLAY, elements.get(2).senderEvidence().kind());
    assertNull(elements.get(2).senderEvidence().identity());
    assertEquals(UNKNOWN, elements.get(3).senderEvidence().kind());
    assertNull(elements.get(3).senderEvidence().identity());
    assertNull(elements.get(4).author());
    assertEquals(UNKNOWN, elements.get(4).senderEvidence().kind());
    assertNull(elements.get(4).senderEvidence().identity());
  }

  @Test
  void requiresAnExplicitUserOpenidForC2cNodeAuthors() {
    var message =
        incoming(
                "C2C_MESSAGE_CREATE",
                Map.of(
                    "message_type",
                    102,
                    "author",
                    Map.of("user_openid", "outer-id"),
                    "msg_elements",
                    List.of(
                        Map.of("author", Map.of("user_openid", "node-user")),
                        Map.of("author", Map.of("id", "legacy", "member_openid", "other-scope")))))
            .message();
    var elements = message.content().elements();
    assertEquals(SCENE_OPENID, elements.getFirst().senderEvidence().kind());
    assertEquals("user_openid", elements.getFirst().senderEvidence().identity().kind());
    assertEquals("node-user", elements.getFirst().senderEvidence().identity().value());
    assertEquals("legacy", elements.getLast().author().identity().value());
    assertEquals(UNKNOWN, elements.getLast().senderEvidence().kind());
    assertNull(elements.getLast().senderEvidence().identity());
  }

  @Test
  void keepsTextForwardAuthorsAsDisplayNamesOnly() {
    var message =
        group(
                Map.of(
                    "message_type",
                    102,
                    "author",
                    Map.of("member_openid", "outer-id"),
                    "content",
                    "[聊天记录]\n=== 消息 1 ===\n[发送者] 用户1\n=== 消息 2 ===\n[消息内容] 匿名"))
            .message();
    assertTrue(message.content().elements().isEmpty());
    var entries = message.content().merged().formatted().entries();
    assertEquals(TEXT_DISPLAY, entries.getFirst().senderEvidence().kind());
    assertEquals("用户1", entries.getFirst().senderEvidence().displayName());
    assertNull(entries.getFirst().senderEvidence().identity());
    assertEquals(UNKNOWN, entries.getLast().senderEvidence().kind());
    assertNull(entries.getLast().senderEvidence().displayName());
  }

  @Test
  void usesParsedSelfMentionForFullGroupMessagesAndPreservesOtherEventRules() {
    var notMe = Map.of("scope", "group", "is_you", false);
    var me = Map.of("scope", "group", "is_you", true);
    var event = group(Map.of("mentions", List.of(notMe, me)));
    assertTrue(event.message().toMe());
    assertTrue(event.message().content().mentions().getLast().isYou());
    assertEquals("group", event.message().content().mentions().getLast().scope());
    assertTrue(((MessageEvent) CODEC.decode(CODEC.encode(event))).message().toMe());
    assertFalse(group(Map.of("mentions", List.of(notMe, Map.of("bot", true)))).message().toMe());
    assertFalse(group(Map.of()).message().toMe());
    assertTrue(
        incoming("GROUP_AT_MESSAGE_CREATE", Map.of("group_openid", "group")).message().toMe());
    assertTrue(incoming("C2C_MESSAGE_CREATE", Map.of("openid", "user")).message().toMe());
    assertTrue(incoming("DIRECT_MESSAGE_CREATE", Map.of("guild_id", "guild")).message().toMe());
    assertTrue(incoming("AT_MESSAGE_CREATE", Map.of("channel_id", "channel")).message().toMe());
    assertFalse(
        incoming("MESSAGE_CREATE", Map.of("channel_id", "channel", "mentions", List.of(me)))
            .message()
            .toMe());
  }

  @Test
  void separatesReplySequenceFromMessageAndReferenceIndexes() {
    var first = group(Map.of("msg_seq", 1));
    var retry = group(Map.of("msg_seq", 2));
    assertEquals(first.key(), retry.key());
    assertEquals("", first.message().index());
    assertEquals("", first.message().content().sceneContext().messageIndex().value());
    assertEquals(1, first.message().raw().get("msg_seq"));
    assertEquals(
        "REFIDX_top", group(Map.of("msg_seq", 3, "msg_idx", "REFIDX_top")).message().index());
    assertEquals(
        "REFIDX_ext",
        group(Map.of("msg_seq", 3, "ext_info", Map.of("ref_idx", "REFIDX_ext"))).message().index());

    var indexed =
        group(
                Map.of(
                    "msg_seq",
                    3,
                    "message_scene",
                    Map.of("ext", List.of("msg_idx=REFIDX_self", "ref_msg_idx=REFIDX_quote"))))
            .message();
    assertEquals("REFIDX_self", indexed.index());
    assertEquals("REFIDX_quote", indexed.content().reference().index().value());
    var referenceOnly = group(Map.of("msg_seq", 3, "ref_msg_idx", "REFIDX_quote")).message();
    assertEquals("", referenceOnly.index());
    assertEquals("REFIDX_quote", referenceOnly.content().reference().index().value());
  }

  @Test
  void readsLegacyCompactMessagesWithTheirStoredIndexAndMentionFlag() {
    var chat = new ChatRef(BOT, Scene.GROUP, "group", "");
    var legacy =
        CODEC.decodeMessage(
            chat,
            "stored-event",
            """
            {"_astra_v":2,"id":"message","index":"5","text":"original","toMe":false,
             "raw":{"content":"original","msg_seq":5,"mentions":[{"is_you":true}]}}
            """);
    assertEquals("5", legacy.index());
    assertEquals("", legacy.content().sceneContext().messageIndex().value());
    assertFalse(legacy.toMe());
    assertEquals("original", legacy.text());
    assertEquals("original", legacy.displayText());
  }

  @Test
  void resolvesOnlyLocalReferencesWithinTheSameChatAndBot() {
    try (var db = new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve("history.db"), "", "")) {
      var jdbc = new JdbcHistory(db, true, CODEC);
      var history = new ScopedHistory(jdbc, BOT);
      var original = group(Map.of("id", "m1", "msg_idx", "REFIDX_1", "content", "original"));
      jdbc.observe(original);
      jdbc.observe(group(Map.of("id", "temp-target", "msg_idx", "TMP_1")));
      jdbc.observe(group(Map.of("id", "other", "msg_idx", "REFIDX_2")));
      var chat = original.chat();
      var byIndex =
          group(Map.of("message_scene", Map.of("ext", List.of("ref_msg_idx=REFIDX_1"))))
              .message()
              .content()
              .reference();
      assertTrue(byIndex.index().reusable());
      assertEquals(
          original.message(), history.findReference(chat, byIndex).orElseThrow().message());

      var byId =
          group(Map.of("message_reference", Map.of("message_id", "m1")))
              .message()
              .content()
              .reference();
      assertEquals("", byId.index().value());
      assertEquals(original.message(), history.findReference(chat, byId).orElseThrow().message());

      var byMissingIndex =
          group(Map.of("ref_msg_idx", "REFIDX_unknown")).message().content().reference();
      assertTrue(history.findReference(chat, byMissingIndex).isEmpty());
      var byMissingId =
          group(Map.of("message_reference", Map.of("message_id", "unknown")))
              .message()
              .content()
              .reference();
      assertTrue(history.findReference(chat, byMissingId).isEmpty());

      var otherChat = new ChatRef(BOT, Scene.GROUP, "other-group", "");
      var otherBotChat =
          new ChatRef(new BotId("other-app", "production"), Scene.GROUP, chat.id(), "");
      assertTrue(history.findReference(otherChat, byIndex).isEmpty());
      assertTrue(history.findReference(otherChat, byId).isEmpty());
      assertTrue(jdbc.findReference(otherBotChat, byIndex).isEmpty());
      assertTrue(jdbc.findReference(otherBotChat, byId).isEmpty());
      assertThrows(IllegalArgumentException.class, () -> history.findReference(otherBotChat, byId));

      var temporary = group(Map.of("ref_msg_idx", "TMP_1")).message().content().reference();
      assertEquals(MessageIndex.Kind.TEMPORARY, temporary.index().kind());
      assertTrue(jdbc.findByIndex(chat, "TMP_1").isPresent());
      assertTrue(history.findReference(chat, temporary).isEmpty());
      for (String index : List.of("TMP_1", "REFIDX_2", "REFIDX_unknown")) {
        var withId =
            group(Map.of("ref_msg_idx", index, "message_reference", Map.of("message_id", "m1")))
                .message()
                .content()
                .reference();
        assertEquals(
            original.message(), history.findReference(chat, withId).orElseThrow().message());
      }
      var disabled = new JdbcHistory(db, false, CODEC);
      assertThrows(HistoryDisabledException.class, () -> disabled.findReference(chat, temporary));
    }
  }

  private static MessageEvent group(Map<String, Object> fields) {
    var raw = new LinkedHashMap<String, Object>();
    raw.put("group_openid", "group");
    raw.putAll(fields);
    return incoming(GROUP_MESSAGE, raw);
  }

  private static MessageEvent incoming(String type, Map<String, Object> fields) {
    var raw = new LinkedHashMap<String, Object>();
    raw.put("id", "message");
    raw.putAll(fields);
    return (MessageEvent) CODEC.normalize(BOT, Map.of("t", type, "d", raw));
  }

  private static String largeHistory() {
    var body = new StringBuilder("[群聊的聊天记录]\n");
    for (int i = 1; i <= 82; i++) {
      body.append("=== 消息 %d ===\n[发送者] 用户%d\n".formatted(i, i));
      body.append("[附件1] 类型:图片 文件名:photo%d.jpg ".formatted(i));
      body.append("URL:https://example.test/photo?token=");
      if (i == 82) body.append("x".repeat(32_748 - body.length() - 1));
      else body.append("x".repeat(280));
      body.append('\n');
    }
    return body.toString();
  }
}
