package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import top.hetaoawa.astra.api.BotId;
import top.hetaoawa.astra.api.MessageContent;
import top.hetaoawa.astra.api.MessageEvent;
import top.hetaoawa.astra.qq.QqEventCodec;

class ChatHistoryFormattingTest {
  private static final QqEventCodec CODEC = new QqEventCodec();
  private static final BotId BOT = new BotId("bot", "production");
  private static final String DOWNLOAD =
      "https://multimedia.nt.qq.com.cn/download?appid=REDACTED_APP_ID_4";
  private static final String SAMPLE_A =
      """
      [群聊的聊天记录]
      === 消息 1 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户1
      [附件1] 类型:图片 文件名:REDACTED_FILE.jpg 尺寸:2880x1920 大小:2.8MB URL:%s&fileid=REDACTED_FILE_ID_5&rkey=SIGN_6&spec=SIGN_7

      === 消息 2 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户1
      [附件1] 类型:图片 文件名:REDACTED_FILE.jpg 尺寸:2880x1920 大小:2.8MB URL:%s&fileid=REDACTED_FILE_ID_5&rkey=SIGN_8&spec=SIGN_7
      """.formatted(DOWNLOAD, DOWNLOAD);
  private static final String SAMPLE_B1 =
      """
      %s
      === 消息 1 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户1

      === 消息 2 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户1
      """;
  private static final String SAMPLE_B2 =
      """
      [群聊的聊天记录]
      === 消息 1 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户1
      [关联消息]
      --- 第1条 ---
          [消息内容] <REDACTED_TEXT>
          [消息类型] 引用消息
      """;
  private static final String SAMPLE_C =
      """
      [群聊的聊天记录]
      === 消息 1 ===
      [发送者] 用户1

      === 消息 2 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户2

      === 消息 3 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户2

      === 消息 4 ===
      [发送者] 用户1

      === 消息 5 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户2

      === 消息 6 ===
      [消息内容] <REDACTED_TEXT>
      [发送者] 用户2
      """;

  @Test
  void parsesStandaloneAttachmentsAfterSenderAndPreservesOriginalText() {
    var event = incoming(SAMPLE_A);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    assertEquals(2, record.entries().size());
    var attachment = record.entries().getFirst().attachments().getFirst();
    assertEquals(1, attachment.ordinal());
    assertEquals("图片", attachment.typeLabel());
    assertEquals("REDACTED_FILE.jpg", attachment.filename());
    assertEquals("2880x1920", attachment.dimensions());
    assertEquals("2.8MB", attachment.sizeText());
    assertEquals(DOWNLOAD + "&fileid=REDACTED_FILE_ID_5&rkey=SIGN_6&spec=SIGN_7", attachment.url());
    assertEquals(
        SAMPLE_A.lines().filter(line -> line.startsWith("[附件1]")).findFirst().orElseThrow(),
        attachment.raw());
    var second = record.entries().getLast().attachments().getFirst();
    assertEquals(DOWNLOAD + "&fileid=REDACTED_FILE_ID_5&rkey=SIGN_8&spec=SIGN_7", second.url());
    assertEquals(
        "用户1: <REDACTED_TEXT>\n[图片: REDACTED_FILE.jpg]",
        record.entries().getFirst().displayText());
    assertEquals(SAMPLE_A, event.message().text());
    assertEquals(
        "1. 用户1: <REDACTED_TEXT>\n[图片: REDACTED_FILE.jpg]\n"
            + "2. 用户1: <REDACTED_TEXT>\n[图片: REDACTED_FILE.jpg]",
        event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void retainsCustomAndEmptyTitles() {
    for (String title :
        List.of(
            "", "[用户的聊天记录]", "[测试群的聊天记录]", "[用户1和用户2的聊天记录]", "[聊天记录]", "[群聊聊天记录]")) {
      var event = incoming(SAMPLE_B1.formatted(title));
      var record = event.message().content().merged().formatted();
      assertTrue(record.complete(), title);
      assertEquals(title, record.title());
      assertEquals("1. 用户1: <REDACTED_TEXT>\n2. 用户1: <REDACTED_TEXT>", event.message().displayText());
    }
  }

  @Test
  void displaysIndentedRelatedQuote() {
    var event = incoming(SAMPLE_B2);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    var parent = record.entries().getFirst();
    assertEquals(1, parent.related().size());
    var child = parent.related().getFirst();
    assertTrue(child.complete());
    assertEquals(1, child.ordinal());
    assertEquals("引用消息", child.messageTypeLabel());
    assertEquals("1. 用户1: <REDACTED_TEXT>\n    <REDACTED_TEXT>", event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void keepsUnindentedRelatedContentUntilAParentField() {
    var event =
        incoming(
            """
            [聊天记录]
            === 消息 1 ===
            [关联消息]
            --- 第1条 ---
                [消息内容] first
            second
            [附件2] 类型:图片
            [发送者] 用户1
            """);
    var record = event.message().content().merged().formatted();
    var parent = record.entries().getFirst();
    var child = parent.related().getFirst();
    assertEquals("first\nsecond", child.content());
    assertTrue(child.complete());
    assertTrue(record.complete());
    assertEquals("用户1", parent.senderName());
    assertEquals(2, parent.attachments().getFirst().ordinal());
    assertEquals("1. 用户1: [图片]\n    first\n    second", event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void rejectsUnindentedTextAfterRelatedContentHasEnded() {
    for (String field : List.of("[发送者] 用户2", "[消息类型] 引用消息")) {
      String body =
          """
          [聊天记录]
          === 消息 1 ===
          [关联消息]
          --- 第1条 ---
              [消息内容] first
              %s
          未知行
          [发送者] 用户1
          """.formatted(field);
      var event = incoming(body);
      var record = event.message().content().merged().formatted();
      var child = record.entries().getFirst().related().getFirst();
      assertEquals("first", child.content());
      assertFalse(child.complete());
      assertFalse(record.complete());
      assertEquals(body, event.message().displayText());
    }
  }

  @Test
  void keepsUnindentedAttachmentLikeTextInRelatedContent() {
    var event =
        incoming(
            """
            [聊天记录]
            === 消息 1 ===
            [关联消息]
            --- 第1条 ---
                [消息内容] first
            [附件1]请查看
            [附件0] 类型:图片
            [附件2147483648] 类型:图片
            [发送者] 用户1
            """);
    var record = event.message().content().merged().formatted();
    var parent = record.entries().getFirst();
    assertTrue(record.complete());
    assertTrue(parent.attachments().isEmpty());
    assertEquals("用户1", parent.senderName());
    assertEquals(
        "first\n[附件1]请查看\n[附件0] 类型:图片\n[附件2147483648] 类型:图片",
        parent.related().getFirst().content());
  }

  @Test
  void relatedAttachmentOnlyChildrenEndAtSiblingMarkersAndParentFields() {
    var event =
        incoming(
            """
            [群聊的聊天记录]
            === 消息 1 ===
            [消息内容] 正文
            [附件1] 类型:文件 文件名:two words.txt
            [关联消息]\s\t
            --- 第1条 ---\s
                [附件1] 类型:视频 文件名:clip.mp4 URL:%s

            --- 第2条 ---
                [消息类型] 引用消息
                [附件2] 类型:图片
            [发送者] 用户1
            [附件2] 类型:未知\s
            """
                .formatted(DOWNLOAD)
                .replace("\n", "\r\n"));
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    var parent = record.entries().getFirst();
    assertEquals("用户1", parent.senderName());
    assertEquals("正文", parent.content());
    assertEquals(List.of(1, 2), parent.attachments().stream().map(a -> a.ordinal()).toList());
    assertEquals("[附件2] 类型:未知 ", parent.attachments().getLast().raw());
    assertEquals(2, parent.related().size());
    for (var child : parent.related()) {
      assertTrue(child.complete());
      assertTrue(child.content().isEmpty());
    }
    var video = parent.related().getFirst().attachments().getFirst();
    assertEquals(DOWNLOAD, video.url());
    assertEquals("    [附件1] 类型:视频 文件名:clip.mp4 URL:" + DOWNLOAD, video.raw());
    var image = parent.related().getLast().attachments().getFirst();
    assertEquals(2, image.ordinal());
    assertNull(image.filename());
    assertNull(image.dimensions());
    assertNull(image.sizeText());
    assertNull(image.url());
    assertEquals(
        "1. 用户1: 正文\n[文件: two words.txt]\n[附件]\n    [视频: clip.mp4]\n    [图片]",
        event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void formatsAllSixNodesIncludingSenderOnlyPlaceholders() {
    var event = incoming(SAMPLE_C);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    assertEquals(6, record.entries().size());
    assertTrue(record.entries().stream().allMatch(MessageContent.FormattedEntry::complete));
    assertEquals("", record.entries().get(0).content());
    assertEquals("", record.entries().get(3).content());
    assertEquals(
        """
        1. 用户1: [空消息]
        2. 用户2: <REDACTED_TEXT>
        3. 用户2: <REDACTED_TEXT>
        4. 用户1: [空消息]
        5. 用户2: <REDACTED_TEXT>
        6. 用户2: <REDACTED_TEXT>
        """.stripTrailing(),
        event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void formatsAll82NodesAnd90AttachmentsInProductionSizedText() {
    String body = largeHistory();
    assertEquals(32_748, body.length());
    assertEquals(0, body.lines().filter(line -> line.startsWith("[消息内容]")).count());
    assertEquals(90, body.lines().filter(line -> line.startsWith("[附件")).count());
    var event = incoming(body);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    assertEquals(82, record.entries().size());
    assertEquals(90, record.entries().stream().mapToInt(e -> e.attachments().size()).sum());
    for (int i = 1; i <= 82; i++) {
      var entry = record.entries().get(i - 1);
      assertEquals(i, entry.ordinal());
      assertTrue(entry.complete(), "node " + i);
      assertEquals("", entry.content());
      assertEquals(i >= 3 && i <= 10 ? 2 : 1, entry.attachments().size());
      for (int j = 1; j <= entry.attachments().size(); j++) {
        var attachment = entry.attachments().get(j - 1);
        assertEquals(j, attachment.ordinal());
        assertEquals(
            "REDACTED_FILE_" + i + "_" + j + (i == 1 ? ".jpeg" : ".jpg"), attachment.filename());
        assertTrue(attachment.url().startsWith(DOWNLOAD + "&fileid=REDACTED_FILE_ID_" + i + "_" + j));
        assertTrue(attachment.url().endsWith("&spec=SIGN_7"));
      }
    }
    String display = event.message().displayText();
    assertEquals(90, display.lines().filter(line -> line.contains("[图片:")).count());
    assertTrue(display.startsWith("1. 用户1: [图片: REDACTED_FILE_1_1.jpeg]"));
    assertTrue(display.endsWith("82. 用户1: [图片: REDACTED_FILE_82_1.jpg]"));
    assertTrue(display.length() < body.length());
    assertClean(display);
    assertEquals(body, event.message().text());
  }

  @Test
  void compactMessageCodecReconstructsFormattedHistoryFromRawBody() {
    for (String body :
        List.of(SAMPLE_A, SAMPLE_B1.formatted("[用户的聊天记录]"), SAMPLE_B2, SAMPLE_C, largeHistory())) {
      var event = incoming(body);
      String encoded = CODEC.encodeMessage(event.chat(), event.data().key(), event.message(), false);
      assertTrue(encoded.contains("\"_astra_v\":2"));
      assertFalse(encoded.contains("\"segments\":"));
      var decoded = CODEC.decodeMessage(event.chat(), event.data().key(), encoded);
      assertEquals(body, decoded.text());
      assertEquals(event.message(), decoded);
      assertEquals(event.message().displayText(), decoded.displayText());
      assertClean(decoded.displayText());
    }
  }

  @Test
  void displaysOriginalMergedBodyWithoutFormattedOrStructuredEntries() {
    String body = "非结构化的聊天记录内容";
    var event = incoming(body);
    var merged = event.message().content().merged();
    assertNull(merged.formatted());
    assertTrue(event.message().content().elements().isEmpty());
    assertEquals(body, merged.displayText());
    assertEquals(body, event.message().displayText());
  }

  @Test
  void displaysStructuredAttachmentsAndArkWhenElementTextIsEmpty() {
    var event =
        incoming(
            "",
            List.of(
                Map.of(
                    "content",
                    "",
                    "attachments",
                    List.of(
                        Map.of("url", DOWNLOAD, "content_type", "image/jpeg", "filename", "photo.jpg"))),
                Map.of("attachments", List.of(Map.of("url", DOWNLOAD, "content_type", "voice"))),
                Map.of("attachments", List.of(Map.of("url", DOWNLOAD, "content_type", "audio/ogg"))),
                Map.of("ark_data", Map.of("prompt", "打开卡片", "fields", Map.of("title", "标题"))),
                Map.of("content", "原有正文", "attachments", List.of(Map.of("url", DOWNLOAD)))));
    var elements = event.message().content().elements();
    assertEquals("[语音]", elements.get(1).displayText());
    assertEquals("[语音]", elements.get(2).displayText());
    assertEquals("[图片: photo.jpg]\n[语音]\n[语音]\n[卡片: 标题]\n原有正文", event.message().displayText());
    assertClean(event.message().displayText());
  }

  @Test
  void acceptsRecognizedFieldsWithoutTextAndKeepsLegacyConstructor() {
    var event =
        incoming(
            """
            [聊天记录]
            === 消息 1 ===
            [附件1]
            === 消息 2 ===
            [消息类型] 引用消息
            """);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    assertNull(record.entries().getFirst().attachments().getFirst().typeLabel());
    assertEquals("1. [附件]\n2. [空消息]", event.message().displayText());
    var legacy =
        new MessageContent.FormattedEntry(1, "正文", "用户1", null, false, List.of(), "原文", true);
    assertEquals(List.of(), legacy.attachments());
    assertEquals("用户1: 正文", legacy.displayText());
  }

  @Test
  void preservesAttachmentLikeTextInsideMultilineContent() {
    var event =
        incoming(
            """
            [聊天记录]
            === 消息 1 ===
            [消息内容] 正文
            [附件1]请查看
            正文续行
            [发送者] 用户1
            """);
    var record = event.message().content().merged().formatted();
    assertTrue(record.complete());
    var entry = record.entries().getFirst();
    assertTrue(entry.attachments().isEmpty());
    assertEquals("正文\n[附件1]请查看\n正文续行", entry.content());
    assertEquals("1. 用户1: 正文\n[附件1]请查看\n正文续行", event.message().displayText());
  }

  @Test
  void keepsMalformedNumberedTextIncompleteAndFallsBackToOriginal() {
    for (String body :
        List.of(
            "前置文本\n[聊天记录]\n=== 消息 1 ===\n[发送者] 用户1",
            "[其他类型]\n=== 消息 1 ===\n[消息内容] 正文",
            "[聊天记录]\n=== 消息 1 ===\n随意文字",
            "[聊天记录]\n=== 消息 1 ===\n[发送者] 用户1\n未知字段",
            "[聊天记录]\n=== 消息 1 ===\n",
            "[聊天记录]\n=== 消息 2 ===\n[发送者] 用户1",
            "[聊天记录]\n=== 消息 1 ===\n[关联消息]",
            "[聊天记录]\n=== 消息 1 ===\n[消息内容] xxx\n[关联消息]\n[发送者] 用户1",
            "[聊天记录]\n=== 消息 1 ===\n[发送者] 用户1\n[附件1] 未知格式文本",
            "[聊天记录]\n=== 消息 1 ===\n[消息内容] xxx\n[附件1] 乱码 类型:图片",
            "[聊天记录]\n=== 消息 1 ===\n[关联消息]\n--- 第1条 ---\n   [发送者] 用户1",
            "[聊天记录]\n=== 消息 1 ===\n[关联消息]\n--- 第2条 ---\n    [发送者] 用户1")) {
      var event = incoming(body);
      assertFalse(event.message().content().merged().formatted().complete(), body);
      assertEquals(body, event.message().displayText());
    }
  }

  @Test
  void readsLegacyFullMessageJsonWithoutFormattedAttachmentField() {
    var event = incoming(SAMPLE_A);
    var decoded =
        CODEC.decodeMessage(
            event.chat(),
            event.data().key(),
            """
            {
              "text": "原文",
              "content": {
                "merged": {
                  "elements": [],
                  "formatted": {
                    "entries": [{"ordinal": 1, "content": "正文", "related": [], "complete": true}],
                    "complete": true
                  }
                }
              }
            }
            """);
    assertTrue(decoded.content().merged().formatted().entries().getFirst().attachments().isEmpty());
    assertEquals("原文", decoded.text());
    assertEquals("1. 正文", decoded.displayText());
  }

  private static void assertClean(String display) {
    for (String raw :
        List.of(
            "[消息内容]", "[发送者]", "[消息类型]", "[关联消息]", "--- 第", "[附件1]", "[附件2]", "URL:", "https://",
            "rkey=")) {
      assertFalse(display.contains(raw), raw);
    }
  }

  private static MessageEvent incoming(String body) {
    return incoming(body, List.of());
  }

  private static MessageEvent incoming(String body, List<Map<String, Object>> elements) {
    var raw =
        new LinkedHashMap<>(
            Map.<String, Object>of(
                "id", "m102", "group_openid", "group", "content", body, "message_type", 102,
                "author", Map.of("member_openid", "member")));
    if (!elements.isEmpty()) raw.put("msg_elements", elements);
    return (MessageEvent) CODEC.normalize(BOT, Map.of("t", "GROUP_MESSAGE_CREATE", "d", raw));
  }

  private static String largeHistory() {
    // Extend the redacted signature tokens to match the production body's UTF-16 length.
    int padding = 32_748 - largeHistory(0, 0).length();
    return largeHistory(padding / 90, padding % 90);
  }

  private static String largeHistory(int padding, int remainder) {
    var body = new StringBuilder("[群聊的聊天记录]\n");
    for (int i = 1; i <= 82; i++) {
      body.append("=== 消息 ").append(i).append(" ===\n[发送者] 用户1\n");
      int attachmentCount = i >= 3 && i <= 10 ? 2 : 1;
      for (int j = 1; j <= attachmentCount; j++) {
        String dimensions = i == 1 ? "1289x2800" : "720x3580";
        String size = i == 1 ? "277.6KB" : "289.7KB";
        String suffix = i == 1 ? ".jpeg" : ".jpg";
        body.append(
            "[附件%d] 类型:图片 文件名:REDACTED_FILE_%d_%d%s 尺寸:%s 大小:%s URL:%s&fileid=REDACTED_FILE_ID_%d_%d&rkey=SIGN_%d_%d_%s&spec=SIGN_7\n"
                .formatted(
                    j, i, j, suffix, dimensions, size, DOWNLOAD, i, j, i, j,
                    "A".repeat(i == 1 && j == 1 ? padding + remainder : padding)));
      }
      body.append('\n');
    }
    return body.toString();
  }
}
