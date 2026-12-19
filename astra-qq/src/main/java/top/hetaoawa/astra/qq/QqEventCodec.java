package top.hetaoawa.astra.qq;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;

public final class QqEventCodec implements EventCodec {
  private static final Set<String> MESSAGE_EVENT_TYPES =
      Set.of(
          "GROUP_AT_MESSAGE_CREATE",
          "GROUP_MESSAGE_CREATE",
          "C2C_MESSAGE_CREATE",
          "AT_MESSAGE_CREATE",
          "MESSAGE_CREATE",
          "DIRECT_MESSAGE_CREATE");

  public String encode(Event event) {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("kind", event.getClass().getSimpleName());
    json.put("data", event.data());
    if (event instanceof MessageEvent m) {
      var msg = m.message();
      if (msg.content() != null
          && !msg.raw().isEmpty()
          && MESSAGE_EVENT_TYPES.contains(m.data().platformType())
          && msg.raw().equals(m.data().raw())) {
        Map<String, Object> compact = new LinkedHashMap<>();
        compact.put("id", msg.id());
        compact.put("index", msg.index());
        compact.put("text", msg.text());
        compact.put("toMe", msg.toMe());
        json.put("messageCompact", true);
        json.put("message", compact);
      } else json.put("message", msg);
    }
    if (event instanceof RequestEvent r) json.put("request", r.request());
    if (event instanceof NoticeEvent n) {
      json.put("memberChange", n.memberChange());
      if (n.details() != null) {
        json.put("detailsKind", n.details().getClass().getSimpleName());
        json.put("details", n.details());
      }
    }
    if (event instanceof MetaEvent m) json.put("details", m.details());
    if (event instanceof MessageRecallEvent r) {
      json.put("messageId", r.messageId());
      json.put("messageIndex", r.messageIndex());
      json.put("originalMessage", r.originalMessage());
      json.put("operator", r.operator());
    }
    return QqJson.write(json);
  }

  public Event decode(String json) {
    try {
      var node = QqJson.MAPPER.readTree(json);
      var data = QqJson.MAPPER.treeToValue(node.get("data"), EventData.class);
      return switch (node.get("kind").asText()) {
        case "MessageEvent" -> {
          var msgNode = node.get("message");
          Message msg =
              node.path("messageCompact").asBoolean(false)
                  ? reconstructMessage(
                      data.chat(),
                      data.key(),
                      msgNode.path("id").asText(""),
                      msgNode.path("index").asText(""),
                      msgNode.path("text").asText(""),
                      msgNode.path("toMe").asBoolean(false),
                      data.raw())
                  : QqJson.MAPPER.treeToValue(msgNode, Message.class);
          yield new MessageEvent(data, msg);
        }
        case "MessageRecallEvent" ->
            new MessageRecallEvent(
                data,
                node.get("messageId").asText(),
                node.path("messageIndex").asText(""),
                node.hasNonNull("originalMessage")
                    ? QqJson.MAPPER.treeToValue(node.get("originalMessage"), Message.class)
                    : null,
                node.hasNonNull("operator")
                    ? QqJson.MAPPER.treeToValue(node.get("operator"), PlatformMember.class)
                    : null);
        case "NoticeEvent" -> {
          var memberChange =
              node.hasNonNull("memberChange")
                  ? QqJson.MAPPER.treeToValue(node.get("memberChange"), MemberChange.class)
                  : null;
          var details =
              node.hasNonNull("details")
                  ? QqJson.MAPPER.treeToValue(
                      node.get("details"),
                      QqNoticeParser.storedType(node.path("detailsKind").asText()))
                  : null;
          String type = data.platformType();
          if (isBotSetting(type) || type.equals("GROUP_MEMBER_ROLE_CHANGE")) {
            // Historical GROUP_MSG_RECEIVE/REJECT merged into GROUP_BOT_RECV_SCOPE_CHANGE on 2026-12-18.
            if (details == null) details = QqNoticeParser.parse(type, data.raw());
            if (memberChange == null && type.equals("GROUP_MEMBER_ROLE_CHANGE"))
              memberChange = QqMemberEvents.change(
                  data.bot(), data.chat().scene(), type, data.raw(), data.occurredAt());
            yield new NoticeEvent(data, memberChange, details);
          }
          yield normalizeInteraction(new NoticeEvent(data, memberChange, details));
        }
        case "RequestEvent" ->
            new RequestEvent(
                data,
                node.hasNonNull("request")
                    ? QqJson.MAPPER.treeToValue(node.get("request"), GroupJoinRequest.class)
                    : null);
        case "MetaEvent" ->
            new MetaEvent(
                data,
                node.hasNonNull("details")
                    ? QqJson.MAPPER.treeToValue(node.get("details"), GatewayDetails.class)
                    : null);
        default -> new RawEvent(data);
      };
    } catch (Exception e) {
      throw new IllegalArgumentException("Invalid queued event", e);
    }
  }

  @Override
  public String encodeMessage(ChatRef chat, String eventKey, Message message, boolean outgoing) {
    if (outgoing || message == null || message.content() == null || message.raw().isEmpty())
      return null;
    Map<String, Object> compact = new LinkedHashMap<>();
    compact.put("_astra_v", 2);
    compact.put("id", message.id());
    compact.put("index", message.index());
    compact.put("text", message.text());
    compact.put("toMe", message.toMe());
    compact.put("raw", message.raw());
    return QqJson.write(compact);
  }

  @Override
  public Message decodeMessage(ChatRef chat, String eventKey, String json) {
    try {
      var node = QqJson.MAPPER.readTree(json);
      if (node.path("_astra_v").asInt(0) == 2) {
        @SuppressWarnings("unchecked")
        Map<String, Object> raw =
            node.hasNonNull("raw")
                ? QqJson.MAPPER.treeToValue(node.get("raw"), Map.class)
                : Map.of();
        return reconstructMessage(
            chat,
            eventKey,
            node.path("id").asText(""),
            node.path("index").asText(""),
            node.path("text").asText(""),
            node.path("toMe").asBoolean(false),
            raw);
      }
      return QqJson.MAPPER.treeToValue(node, Message.class);
    } catch (Exception e) {
      throw new IllegalArgumentException("Invalid stored message JSON", e);
    }
  }

  public static Message reconstructMessage(
      ChatRef chat,
      String eventKey,
      String id,
      String index,
      String text,
      boolean toMe,
      Map<String, Object> raw) {
    Map<String, Object> payload = raw == null ? Map.of() : raw;
    return new Message(
        id,
        index,
        text,
        buildSegments(text, payload),
        toMe,
        payload,
        QqMessageParser.parse(chat.bot(), chat.scene(), payload, eventKey));
  }

  private static List<Message.Segment> buildSegments(String text, Map<String, Object> raw) {
    var segments = new ArrayList<Message.Segment>();
    if (text != null && !text.isEmpty()) segments.add(new Message.Segment("text", Map.of("text", text)));
    for (String field : List.of("attachments", "mentions", "msg_elements"))
      if (raw.get(field) instanceof List<?> list)
        for (Object item : list) segments.add(new Message.Segment(field, QqJson.object(item)));
    for (String field : List.of("ark_data", "embeds", "message_reference"))
      if (raw.containsKey(field))
        segments.add(
            new Message.Segment(
                field,
                raw.get(field) instanceof Map<?, ?>
                    ? QqJson.object(raw.get(field))
                    : Map.of("value", raw.get(field))));
    return segments;
  }

  public Event normalize(BotId bot, Map<String, Object> payload) {
    String type = QqJson.string(payload.get("t"));
    long opcode = QqJson.number(payload.get("op"), 0);
    if (type.isBlank() && opcode != 0) type = "OPCODE_" + opcode;
    var raw = QqJson.object(payload.get("d"));
    var target = raw.get("message") instanceof Map<?, ?> ? QqJson.object(raw.get("message")) : raw;
    String group = QqJson.string(raw.get("group_openid")),
        channel = QqJson.string(target.get("channel_id")),
        guild = QqJson.string(target.get("guild_id"));
    var author = QqJson.object(target.get("author"));
    var user = QqJson.object(raw.get("user"));
    var resolved = QqJson.object(QqJson.object(raw.get("data")).get("resolved"));
    Scene scene;
    String chatId;
    if (type.startsWith("DIRECT_MESSAGE_")) {
      scene = Scene.CHANNEL_DM;
      chatId = guild;
    } else if (!group.isBlank()) {
      scene = Scene.GROUP;
      chatId = group;
    } else if (!channel.isBlank() || type.startsWith("CHANNEL_")) {
      scene = Scene.CHANNEL;
      chatId = channel.isBlank() ? QqJson.string(raw.get("id")) : channel;
    } else if (type.startsWith("C2C_") || type.startsWith("FRIEND_")) {
      scene = Scene.C2C;
      chatId =
          first(
              author.get("user_openid"),
              raw.get("openid"),
              raw.get("user_openid"),
              author.get("id"));
    } else if (type.equals("INTERACTION_CREATE")) {
      var legacy = legacyInteractionChat(bot, raw);
      scene = legacy.scene();
      chatId = legacy.id();
    } else {
      scene = Scene.SYSTEM;
      chatId = first(raw.get("guild_id"), "bot");
    }
    ChatRef chat = new ChatRef(bot, scene, chatId.isBlank() ? "bot" : chatId, guild);
    String actorId =
        scene == Scene.GROUP
            ? first(
                author.get("member_openid"),
                raw.get("member_openid"),
                raw.get("op_member_openid"),
                raw.get("group_member_openid"),
                author.get("id"))
            : scene == Scene.C2C
                ? first(
                    author.get("user_openid"),
                    raw.get("openid"),
                    raw.get("user_openid"),
                    author.get("id"))
                : first(
                    author.get("id"),
                    user.get("id"),
                    QqJson.object(raw.get("op_user")).get("id"),
                    raw.get("op_user_id"),
                    raw.get("user_id"),
                    raw.get("author_id"),
                    resolved.get("user_id"));
    if (isBotSetting(type)) actorId = QqJson.string(raw.get("op_member_openid"));
    Identity actor =
        actorId.isBlank()
            ? null
            : new Identity(
                bot,
                EntityType.USER,
                scene == Scene.GROUP
                    ? "member_openid"
                    : scene == Scene.C2C ? "user_openid" : "guild_user_id",
                actorId);
    boolean recall =
        Set.of("MESSAGE_DELETE", "PUBLIC_MESSAGE_DELETE", "DIRECT_MESSAGE_DELETE").contains(type);
    // The nested message timestamp describes sending, not the time of recall.
    Instant time =
        parseTime(
            recall
                ? QqJson.string(raw.get("timestamp"))
                : first(raw.get("timestamp"), target.get("timestamp")));
    String platformId = QqJson.string(payload.get("id"));
    String messageId = QqJson.string(target.get("id"));
    String index = index(target);
    boolean message = MESSAGE_EVENT_TYPES.contains(type);
    String key =
        message
            ? Keys.join("message", chat.key(), messageId, index)
            : Keys.join(
                "event",
                chat.key(),
                type,
                platformId.isBlank() ? hash(QqJson.write(raw)) : platformId);
    EventData data = new EventData(key, type, platformId, chat, actor, time, raw);
    if (message) {
      if (messageId.isBlank()) throw new IllegalArgumentException("Message ID missing");
      String text = QqJson.string(raw.get("content"));
      var content = QqMessageParser.parse(bot, scene, raw, key);
      boolean toMe =
          scene == Scene.C2C
              || scene == Scene.CHANNEL_DM
              || type.contains("AT_MESSAGE")
              || (type.equals("GROUP_MESSAGE_CREATE")
                  && content.mentions().stream()
                      .anyMatch(mention -> Boolean.TRUE.equals(mention.isYou())));
      return new MessageEvent(
          data,
          new Message(messageId, index, text, buildSegments(text, raw), toMe, raw, content));
    }
    if (recall)
      return new MessageRecallEvent(
          data,
          messageId,
          index,
          new Message(
              messageId,
              index,
              QqJson.string(target.get("content")),
              List.of(),
              false,
              target,
              QqMessageParser.parse(bot, scene, target, key)),
          QqMessageParser.member(bot, scene, QqJson.object(raw.get("op_user")), Map.of()));
    if (type.equals("GROUP_MEMBER_ROLE_CHANGE"))
      return new NoticeEvent(data, QqMemberEvents.change(bot, scene, type, raw, time),
          QqNoticeParser.parse(type, raw));
    if (type.equals("GROUP_JOIN_REQUEST"))
      return new RequestEvent(data, QqMemberEvents.request(bot, raw));
    if (Set.of(
            "GROUP_MEMBER_ADD",
            "GROUP_MEMBER_REMOVE",
            "GUILD_MEMBER_ADD",
            "GUILD_MEMBER_UPDATE",
            "GUILD_MEMBER_REMOVE")
        .contains(type))
      return new NoticeEvent(data, QqMemberEvents.change(bot, scene, type, raw, time));
    if (Set.of(
                "READY",
                "RESUMED",
                "BOT_CONNECTING",
                "BOT_DISCONNECTED",
                "FRAMEWORK_STARTED",
                "FRAMEWORK_STOPPING")
            .contains(type)
        || opcode != 0)
      return new MetaEvent(
          data,
          new GatewayDetails(
              (int) opcode,
              payload.get("s") == null ? null : QqJson.number(payload.get("s"), -1),
              raw.get("heartbeat_interval") == null
                  ? null
                  : QqJson.number(raw.get("heartbeat_interval"), -1),
              raw.get("version") == null && raw.get("v") == null
                  ? null
                  : (int) QqJson.number(raw.getOrDefault("version", raw.get("v")), -1),
              raw.get("session_id") == null ? null : QqJson.string(raw.get("session_id")),
              QqMessageParser.member(bot, Scene.SYSTEM, user, Map.of()),
              raw.get("shard") instanceof List<?> list
                  ? list.stream().map(v -> (int) QqJson.number(v, -1)).toList()
                  : List.of(),
              raw.get("plain_token") == null ? null : QqJson.string(raw.get("plain_token")),
              raw.get("event_ts") == null ? null : QqJson.string(raw.get("event_ts")),
              payload.get("d"),
              payload));
    if (type.startsWith("GUILD_")
        || type.startsWith("CHANNEL_")
        || type.startsWith("GROUP_")
        || type.startsWith("FRIEND_")
        || type.startsWith("C2C_MSG_")
        || type.startsWith("MESSAGE_AUDIT")
        || type.startsWith("MESSAGE_REACTION")
        || type.startsWith("AUDIO_")
        || type.startsWith("FORUM_")
        || type.startsWith("OPEN_FORUM_")
        || type.equals("INTERACTION_CREATE")
        || type.equals("SUBSCRIBE_MESSAGE_STATUS"))
      return normalizeInteraction(new NoticeEvent(data, null, QqNoticeParser.parse(type, raw)));
    return new RawEvent(data);
  }

  /** Normalizes live and persisted interactions while preserving the ledger key. */
  public static Event normalizeInteraction(Event event) {
    if (!(event instanceof NoticeEvent notice)
        || !"INTERACTION_CREATE".equals(event.data().platformType())) return event;
    var original = notice.data();
    var interaction =
        original.raw().isEmpty() && notice.details() instanceof NoticePayload.Interaction stored
            ? stored
            : QqTypedData.read(NoticePayload.Interaction.class, original.raw());
    var oldChat = original.chat();
    Scene scene = interaction.interactionScene(oldChat.scene());
    String id =
        switch (scene) {
          case GROUP -> interaction.groupOpenid();
          case C2C -> interaction.userOpenid();
          case CHANNEL -> interaction.channelId();
          default -> "bot";
        };
    var chat =
        new ChatRef(oldChat.bot(), scene, id, scene == Scene.CHANNEL ? interaction.guildId() : "");
    Identity legacyActor = original.actor();
    if (scene == Scene.GROUP && !original.raw().isEmpty()) {
      var raw = original.raw();
      String member =
          first(
              QqJson.object(raw.get("author")).get("member_openid"),
              raw.get("member_openid"),
              raw.get("op_member_openid"));
      legacyActor =
          member.isBlank()
              ? null
              : new Identity(chat.bot(), EntityType.USER, "member_openid", member);
    }
    return new NoticeEvent(
        new EventData(
            original.key(),
            original.platformType(),
            original.platformEventId(),
            chat,
            interaction.actor(chat, legacyActor),
            original.occurredAt(),
            original.raw()),
        notice.memberChange(),
        interaction);
  }

  @Override
  public List<String> alternateKeys(Event event) {
    if (event instanceof MessageEvent message
        && MESSAGE_EVENT_TYPES.contains(event.data().platformType())) {
      var raw = event.data().raw();
      var target =
          raw.get("message") instanceof Map<?, ?> ? QqJson.object(raw.get("message")) : raw;
      if (QqJson.string(target.get("msg_seq")).isBlank()) return List.of();
      String current =
          Keys.join("message", message.chat().key(), message.message().id(), index(target));
      String legacy =
          Keys.join("message", message.chat().key(), message.message().id(), index(target, true));
      if (!current.equals(legacy)) return List.of(event.key().equals(current) ? legacy : current);
    }
    if (event instanceof NoticeEvent
        && "INTERACTION_CREATE".equals(event.data().platformType())
        && !QqJson.string(event.data().platformEventId()).isBlank()) {
      String normalized = interactionKey(event.chat(), event.data().platformEventId());
      var raw = event.data().raw();
      String legacy =
          interactionKey(legacyInteractionChat(event.bot(), raw), event.data().platformEventId());
      if (!normalized.equals(legacy))
        return List.of(event.key().equals(legacy) ? normalized : legacy);
    }
    return List.of();
  }

  private static ChatRef legacyInteractionChat(BotId bot, Map<String, Object> raw) {
    var target = raw.get("message") instanceof Map<?, ?> ? QqJson.object(raw.get("message")) : raw;
    String group = QqJson.string(raw.get("group_openid"));
    String channel = QqJson.string(target.get("channel_id"));
    String guild = QqJson.string(target.get("guild_id"));
    if (!group.isBlank()) return new ChatRef(bot, Scene.GROUP, group, guild);
    if (!channel.isBlank()) return new ChatRef(bot, Scene.CHANNEL, channel, guild);
    long chatType = QqJson.number(raw.get("chat_type"), -1);
    Scene scene =
        chatType == 0
            ? Scene.CHANNEL
            : chatType == 1 ? Scene.GROUP : chatType == 2 ? Scene.C2C : Scene.SYSTEM;
    String id = scene == Scene.C2C ? first(raw.get("user_openid"), "bot") : "bot";
    return new ChatRef(bot, scene, id, guild);
  }

  private static String interactionKey(ChatRef chat, String id) {
    return Keys.join("event", chat.key(), "INTERACTION_CREATE", id);
  }

  public static String index(Map<String, Object> body) {
    return index(body, false);
  }

  private static String index(Map<String, Object> body, boolean legacyKey) {
    var scene = QqJson.object(body.get("message_scene"));
    if (scene.get("ext") instanceof List<?> list)
      for (Object entry : list) {
        String value = QqJson.string(entry);
        if (value.startsWith("msg_idx=")) return value.substring(8);
      }
    return first(
        body.get("msg_idx"),
        QqJson.object(body.get("ext_info")).get("ref_idx"),
        legacyKey ? body.get("msg_seq") : null);
  }

  private static String first(Object... values) {
    for (Object value : values) {
      String s = QqJson.string(value);
      if (!s.isBlank()) return s;
    }
    return "";
  }

  private static boolean isBotSetting(String type) {
    return switch (type) {
      case "GROUP_BOT_PROACTIVE_MSG_CHANGE", "GROUP_BOT_RECV_SCOPE_CHANGE",
          "GROUP_BOT_PERMISSION_CHANGE" -> true;
      default -> false;
    };
  }

  private static Instant parseTime(String value) {
    Instant time;
    try {
      time = Instant.parse(value);
    } catch (DateTimeException e) {
      try {
        time = OffsetDateTime.parse(value).toInstant();
      } catch (DateTimeException ignored) {
        long ts = QqJson.number(value, -1);
        if (ts < 0 || ts > Instant.MAX.getEpochSecond()) return Instant.now();
        time = Instant.ofEpochSecond(ts);
      }
    }
    try {
      // Directory and history timestamps must fit a signed millisecond value.
      time.toEpochMilli();
      return time;
    } catch (ArithmeticException overflow) {
      return Instant.now();
    }
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
