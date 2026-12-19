package top.hetaoawa.astra.qq;

import java.util.*;
import top.hetaoawa.astra.api.*;

final class MessageChecks {
  static boolean integer(Object value) {
    return value instanceof Integer || value instanceof Long;
  }

  private static final Set<String> C2C_TEXT_MARKDOWN_FIELDS = Set.of(
      "msg_type", "content", "markdown", "keyboard", "msg_id", "event_id", "msg_seq",
      "message_reference", "is_wakeup", "suggest_prompt");

  static boolean text(Object value) {
    return value instanceof String s && !s.isBlank();
  }

  static C2cStreamChunk validate(String method, String path, Map<String, Object> body) {
    // Raw callers may supply Jackson nodes or records anywhere inside these fields.
    // Inspect their wire representation without coercing reply IDs or stream counters.
    if (body.containsKey("markdown") || body.containsKey("suggest_prompt")) {
      var nested = new LinkedHashMap<String, Object>();
      for (String key : List.of("markdown", "suggest_prompt"))
        if (body.containsKey(key)) nested.put(key, body.get(key));
      body = new LinkedHashMap<>(body);
      body.putAll(QqJson.map(QqJson.write(nested)));
    }
    if (body.get("markdown") instanceof Map<?, ?> md && md.containsKey("style")) {
      if (!(md.get("style") instanceof Map<?, ?> style)
          || style.size() != 1 || !text(style.get("layout")))
        throw new IllegalArgumentException("Expected markdown.style with a nonblank layout");
      if (!"POST".equals(method) || !path.matches("/v2/users/[^/]+/messages")
          || number(body, "msg_type", -1) != 2 || !markdownBody(body)
          || !C2C_TEXT_MARKDOWN_FIELDS.containsAll(body.keySet()))
        throw new IllegalArgumentException("Markdown style requires a C2C Markdown message");
    }
    if ("POST".equals(method) && path.matches("/v2/(users|groups)/[^/]+/(messages|files)")) {
      for (String field : List.of("msg_id", "event_id"))
        if (body.containsKey(field) && !text(body.get(field)))
          throw new IllegalArgumentException("Invalid " + field);
    }
    List<MessagePayload.SuggestPrompt> suggestions = null;
    if (body.containsKey("suggest_prompt")) {
      if (!(body.get("suggest_prompt") instanceof List<?> items)
          || items.isEmpty() || items.size() > 3)
        throw new IllegalArgumentException("Expected 1–3 suggestions");
      suggestions = new ArrayList<>();
      for (Object item : items) {
        if (!(item instanceof Map<?, ?> map) || !(map.get("text") instanceof String s))
          throw new IllegalArgumentException("Suggestion text required");
        suggestions.add(new MessagePayload.SuggestPrompt(s));
      }
    }
    if ("POST".equals(method) && path.matches("/v2/users/[^/]+/stream_messages")) {
      return new C2cStreamChunk(string(body, "input_mode"), number(body, "input_state", 1),
          number(body, "index", 0), string(body, "content_type"), string(body, "content_raw"),
          string(body, "event_id"), string(body, "msg_id"), string(body, "stream_msg_id"),
          null, null, suggestions);
    }
    if (suggestions == null) return null;
    int type = number(body, "msg_type", -1);
    boolean valid = switch (type) {
      case 0 -> text(body.get("content")) && !body.containsKey("markdown");
      case 2 -> markdownBody(body);
      default -> false;
    };
    if (!valid || !"POST".equals(method) || !path.matches("/v2/users/[^/]+/messages")
        || !C2C_TEXT_MARKDOWN_FIELDS.containsAll(body.keySet()))
      throw new IllegalArgumentException("Suggestions require C2C text or Markdown");
    return null;
  }

  private static boolean markdownBody(Map<String, Object> body) {
    if (!(body.get("markdown") instanceof Map<?, ?> md)
        || body.containsKey("content") && !"".equals(body.get("content"))) return false;
    int sources = 0;
    for (String key : List.of("content", "custom_template_id", "template_id")) {
      if (!md.containsKey(key)) continue;
      Object value = md.get(key);
      if (key.equals("template_id") ? !integer(value) || ((Number) value).longValue() <= 0
          : !text(value)) return false;
      sources++;
    }
    return sources == 1;
  }

  static void multipart(String path, Map<String, ?> fields, Map<String, ?> files) {
    Object markdown = fields.get("markdown");
    if (markdown instanceof String json && json.stripLeading().startsWith("{"))
      markdown = QqJson.map(json);
    else if (markdown != null && !(markdown instanceof String))
      markdown = QqJson.map(QqJson.write(markdown));
    if (markdown instanceof Map<?, ?> md && md.containsKey("style")
        || files.containsKey("markdown"))
      throw new IllegalArgumentException("Styled Markdown requires JSON");
    if (path.matches("/v2/users/[^/]+/stream_messages"))
      throw new IllegalArgumentException("Stream chunks require JSON");
    for (String key : List.of("suggest_prompt", "stream_msg_id", "input_mode", "input_state",
        "content_raw", "content_type", "index", "markdown.style", "markdown.style.layout",
        "markdown[style]", "markdown[style][layout]"))
      if (fields.containsKey(key) || files.containsKey(key))
        throw new IllegalArgumentException("JSON field in multipart request: " + key);
  }

  private static String string(Map<String, Object> body, String key) {
    if (!body.containsKey(key)) return null;
    if (body.get(key) instanceof String s) return s;
    throw new IllegalArgumentException("Invalid " + key);
  }

  private static int number(Map<String, Object> body, String key, int fallback) {
    Object value = body.getOrDefault(key, fallback);
    if (integer(value) && ((Number) value).longValue() == ((Number) value).intValue())
      return ((Number) value).intValue();
    throw new IllegalArgumentException("Invalid " + key);
  }
}
