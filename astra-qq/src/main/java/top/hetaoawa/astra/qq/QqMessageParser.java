package top.hetaoawa.astra.qq;

import java.time.*;
import java.util.*;
import java.util.regex.*;
import top.hetaoawa.astra.api.*;

/** Parses documented platform structure; unknown text formats stay intact. */
public final class QqMessageParser {
  private static final Pattern HISTORY_HEADER = Pattern.compile("(?m)^=== 消息 ([0-9]+) ===\\r?$");
  private static final Pattern HISTORY_TITLE = Pattern.compile("\\[[^\\[\\]\\v]*聊天记录\\]");
  private static final Pattern RELATED_HEADER = Pattern.compile("--- 第([0-9]+)条 ---\\h*");
  private static final Pattern ATTACHMENT_HEADER =
      Pattern.compile("\\[附件([0-9]+)\\](?:\\h+(.*))?");
  private static final Pattern ATTACHMENT_FIELD =
      Pattern.compile("(?:^|(?<=\\h))(类型|文件名|尺寸|大小|URL)[:：]");

  private QqMessageParser() {}

  public static MessageContent parse(
      BotId bot, Scene scene, Map<String, Object> raw, String eventKey) {
    var context = QqJson.object(raw.get("message_scene"));
    var ext = strings(context.get("ext"));
    String ref = extValue(ext, "ref_msg_idx"), idx = QqEventCodec.index(raw);
    if (ref.isBlank()) ref = QqJson.string(raw.get("ref_msg_idx"));
    if (ref.isBlank()) ref = QqJson.string(QqJson.object(raw.get("ext_info")).get("ref_msg_idx"));
    var elements = elements(bot, scene, raw.get("msg_elements"), eventKey, 0);
    var reference = QqJson.object(raw.get("message_reference"));
    Integer type = integer(raw.get("message_type"));
    String body = QqJson.string(raw.get("content"));
    MessageContent.Reference quote =
        Objects.equals(type, 103) || !ref.isEmpty() || !reference.isEmpty()
            ? new MessageContent.Reference(
                MessageIndex.observed(ref, eventKey),
                QqJson.string(reference.get("message_id")),
                bool(reference.get("ignore_get_message_error")),
                body,
                elements,
                body)
            : null;
    MessageContent.Merged merged =
        Objects.equals(type, 102)
            ? new MessageContent.Merged(elements, formatted(body), body)
            : null;
    var mentions = new ArrayList<PlatformMember>();
    if (raw.get("mentions") instanceof List<?> list)
      for (Object value : list) {
        var mention = member(bot, scene, QqJson.object(value), Map.of());
        if (mention != null) mentions.add(mention);
      }
    return new MessageContent(
        type,
        member(bot, scene, QqJson.object(raw.get("author")), QqJson.object(raw.get("member"))),
        mentions,
        attachments(raw.get("attachments")),
        ark(raw.get("ark_data")),
        elements,
        quote,
        merged,
        new MessageContent.SceneContext(
            QqJson.string(context.get("source")),
            ext,
            MessageIndex.observed(idx, eventKey),
            MessageIndex.observed(ref, eventKey),
            extValue(ext, "auth_token")),
        raw.get("parallel_message") instanceof Map<?, ?> || Objects.equals(type, 101)
            ? new MessageContent.Parallel(
                raw.get("parallel_message") instanceof Map<?, ?>
                    ? elements(
                        bot,
                        scene,
                        QqJson.object(raw.get("parallel_message")).get("msg_nodes"),
                        eventKey,
                        0)
                    : elements,
                raw.get("parallel_message") instanceof Map<?, ?>
                    ? QqJson.object(raw.get("parallel_message"))
                    : raw)
            : null,
        QqTypedData.read(MessageContent.Metadata.class, raw),
        raw.get("embeds") instanceof List<?> list
            ? list.stream()
                .map(v -> QqTypedData.read(MessageContent.Embed.class, QqJson.object(v)))
                .toList()
            : List.of(),
        raw.get("ark") instanceof Map<?, ?>
            ? QqTypedData.read(MessagePayload.Ark.class, QqJson.object(raw.get("ark")))
            : null);
  }

  public static PlatformMember member(
      BotId bot, Scene scene, Map<String, Object> user, Map<String, Object> membership) {
    if (user.isEmpty() && membership.isEmpty()) return null;
    String kind =
        scene == Scene.GROUP
            ? "member_openid"
            : scene == Scene.C2C ? "user_openid" : "guild_user_id";
    String id =
        QqJson.string(
            user.get(
                scene == Scene.GROUP
                    ? "member_openid"
                    : scene == Scene.C2C ? "user_openid" : "id"));
    // Preserve the legacy identity; sender evidence checks the explicit author field.
    if (id.isBlank()) id = QqJson.string(user.get("id"));
    var merged = new LinkedHashMap<>(user);
    merged.putAll(membership);
    return new PlatformMember(
        id.isBlank() ? null : new Identity(bot, EntityType.USER, kind, id),
        str(user, "id"),
        str(user, "username"),
        str(user, "avatar"),
        bool(user.get("bot")),
        bool(user.get("is_you")),
        str(user, "scope"),
        str(user, "union_openid"),
        str(user, "union_user_account"),
        str(user, "user_openid"),
        str(user, "member_openid"),
        str(user, "member_role"),
        str(membership, "nick"),
        strings(membership.get("roles")),
        instant(membership.get("joined_at")),
        str(user, "member_nickname"),
        merged);
  }

  private static List<MessageContent.Element> elements(
      BotId bot, Scene scene, Object value, String eventKey, int depth) {
    if (!(value instanceof List<?> list)) return List.of();
    if (depth > 64) throw new IllegalArgumentException("Message element nesting exceeds 64");
    var result = new ArrayList<MessageContent.Element>();
    for (Object item : list) {
      var raw = QqJson.object(item);
      String body = QqJson.string(raw.get("content"));
      result.add(
          new MessageContent.Element(
              MessageIndex.observed(str(raw, "msg_idx"), eventKey),
              member(bot, scene, QqJson.object(raw.get("author")), Map.of()),
              integer(raw.get("message_type")),
              body,
              attachments(raw.get("attachments")),
              ark(raw.get("ark_data")),
              elements(bot, scene, raw.get("msg_elements"), eventKey, depth + 1),
              formatted(body),
              raw));
    }
    return List.copyOf(result);
  }

  public static MessageContent.FormattedBody formatted(String value) {
    var matcher = HISTORY_HEADER.matcher(value);
    var starts = new ArrayList<Integer>();
    var ends = new ArrayList<Integer>();
    var ordinals = new ArrayList<Integer>();
    while (matcher.find()) {
      starts.add(matcher.start());
      ends.add(matcher.end());
      try {
        ordinals.add(Integer.parseInt(matcher.group(1)));
      } catch (NumberFormatException e) {
        return new MessageContent.FormattedBody(value, "", List.of(), false);
      }
    }
    if (starts.isEmpty()) return null;
    String title = value.substring(0, starts.getFirst()).strip();
    boolean complete = title.isEmpty() || HISTORY_TITLE.matcher(title).matches();
    var entries = new ArrayList<MessageContent.FormattedEntry>();
    for (int i = 0; i < starts.size(); i++) {
      String original =
          value.substring(ends.get(i), i + 1 < starts.size() ? starts.get(i + 1) : value.length());
      var entry = entry(original, ordinals.get(i), 0, 0);
      complete &= ordinals.get(i) == i + 1 && entry.complete();
      entries.add(entry);
    }
    return new MessageContent.FormattedBody(value, title, entries, complete);
  }

  private static MessageContent.FormattedEntry entry(
      String original, int ordinal, int indent, int depth) {
    if (depth > 64)
      return new MessageContent.FormattedEntry(
          ordinal, original, null, null, false, List.of(), original, false);
    String prefix = " ".repeat(indent);
    var lines = original.split("\\r?\\n", -1);
    var content = new StringBuilder();
    String sender = null, type = null;
    boolean reading = false, seenContent = false, seenField = false, complete = true;
    var related = new ArrayList<MessageContent.FormattedEntry>();
    var attachments = new ArrayList<MessageContent.FormattedAttachment>();
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      if (!line.startsWith(prefix)) {
        if (reading) content.append('\n').append(line);
        else if (!line.isBlank()) complete = false;
        continue;
      }
      String fieldLine = line.substring(indent);
      if (fieldLine.startsWith("[消息内容]")) {
        if (seenContent) complete = false;
        seenContent = true;
        reading = true;
        content.append(field(fieldLine.substring(6)));
      } else if (fieldLine.startsWith("[发送者]")) {
        sender = field(fieldLine.substring(5));
        reading = false;
      } else if (fieldLine.startsWith("[消息类型]")) {
        type = field(fieldLine.substring(6));
        reading = false;
      } else if (fieldLine.stripTrailing().equals("[关联消息]")) {
        reading = false;
        int start = i + 1;
        boolean any = false;
        while (start < lines.length) {
          if (lines[start].isBlank()) {
            start++;
            continue;
          }
          if (!lines[start].startsWith(prefix)) break;
          var header = RELATED_HEADER.matcher(lines[start].substring(indent));
          if (!header.matches()) break;
          int childOrdinal;
          try {
            childOrdinal = Integer.parseInt(header.group(1));
          } catch (NumberFormatException e) {
            complete = false;
            break;
          }
          int end = start + 1;
          while (end < lines.length && !endsRelatedEntry(lines[end], prefix)) end++;
          var child =
              entry(
                  String.join("\n", Arrays.copyOfRange(lines, start + 1, end)),
                  childOrdinal,
                  indent + 4,
                  depth + 1);
          complete &= childOrdinal == related.size() + 1 && child.complete();
          related.add(child);
          any = true;
          start = end;
        }
        complete &= any;
        seenField |= any;
        i = start - 1;
        continue;
      } else {
        var header = ATTACHMENT_HEADER.matcher(fieldLine);
        if (!header.matches()) {
          if (reading) content.append('\n').append(fieldLine);
          else if (!fieldLine.isBlank()) complete = false;
          continue;
        }
        reading = false;
        var attachment = formattedAttachment(header, line);
        if (attachment == null) complete = false;
        else attachments.add(attachment);
      }
      seenField = true;
    }
    String text = content.toString().stripTrailing();
    return new MessageContent.FormattedEntry(
        ordinal,
        text,
        sender,
        type,
        HISTORY_TITLE.matcher(text).matches(),
        related,
        attachments,
        indent == 0 ? original.stripTrailing() : original,
        complete && seenField);
  }

  private static boolean endsRelatedEntry(String line, String parentPrefix) {
    if (!line.startsWith(parentPrefix)) return false;
    String fieldLine = line.substring(parentPrefix.length());
    if (fieldLine.startsWith("[消息内容]")
        || fieldLine.startsWith("[发送者]")
        || fieldLine.startsWith("[消息类型]")
        || fieldLine.stripTrailing().equals("[关联消息]")
        || RELATED_HEADER.matcher(fieldLine).matches()) return true;
    var attachment = ATTACHMENT_HEADER.matcher(fieldLine);
    return attachment.matches() && attachmentOrdinal(attachment) > 0;
  }

  private static int attachmentOrdinal(Matcher header) {
    try {
      return Integer.parseInt(header.group(1));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static MessageContent.FormattedAttachment formattedAttachment(Matcher header, String raw) {
    int ordinal = attachmentOrdinal(header);
    if (ordinal == 0) return null;
    String metadata = Objects.requireNonNullElse(header.group(2), "");
    var matcher = ATTACHMENT_FIELD.matcher(metadata);
    var fields = new HashMap<String, String>();
    String field = null;
    int start = 0;
    while (matcher.find()) {
      if (field == null && !metadata.substring(0, matcher.start()).isBlank()) return null;
      if (field != null)
        fields.putIfAbsent(field, metadata.substring(start, matcher.start()).strip());
      field = matcher.group(1);
      start = matcher.end();
    }
    if (field != null) fields.putIfAbsent(field, metadata.substring(start).strip());
    else if (!metadata.isBlank()) return null;
    return new MessageContent.FormattedAttachment(
        ordinal,
        fields.get("类型"),
        fields.get("文件名"),
        fields.get("尺寸"),
        fields.get("大小"),
        fields.get("URL"),
        raw);
  }

  private static String field(String value) {
    return value.startsWith(" ") ? value.substring(1) : value;
  }

  private static List<MessageContent.Attachment> attachments(Object value) {
    if (!(value instanceof List<?> list)) return List.of();
    return list.stream()
        .map(QqJson::object)
        .map(
            m ->
                new MessageContent.Attachment(
                    str(m, "url"),
                    str(m, "filename"),
                    integer(m.get("width")),
                    integer(m.get("height")),
                    number(m.get("size")),
                    str(m, "content_type"),
                    str(m, "voice_wav_url"),
                    str(m, "asr_refer_text"),
                    m))
        .toList();
  }

  private static MessageContent.Ark ark(Object value) {
    if (!(value instanceof Map<?, ?>)) return null;
    var m = QqJson.object(value);
    return new MessageContent.Ark(
        str(m, "prompt"),
        str(m, "ark_type"),
        str(m, "ark_name"),
        QqJson.object(m.get("fields")),
        m);
  }

  private static String str(Map<String, Object> value, String key) {
    return value.get(key) == null ? null : QqJson.string(value.get(key));
  }

  private static Boolean bool(Object value) {
    return value instanceof Boolean b ? b : null;
  }

  private static Long number(Object value) {
    if (value == null) return null;
    try {
      return Long.valueOf(value.toString());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Integer integer(Object value) {
    Long n = number(value);
    return n == null || n < Integer.MIN_VALUE || n > Integer.MAX_VALUE ? null : n.intValue();
  }

  private static List<String> strings(Object value) {
    return value instanceof List<?> l ? l.stream().map(QqJson::string).toList() : List.of();
  }

  private static String extValue(List<String> ext, String key) {
    return ext.stream()
        .filter(s -> s.startsWith(key + "="))
        .map(s -> s.substring(key.length() + 1))
        .findFirst()
        .orElse("");
  }

  private static Instant instant(Object value) {
    try {
      return OffsetDateTime.parse(QqJson.string(value)).toInstant();
    } catch (Exception e) {
      return null;
    }
  }
}
