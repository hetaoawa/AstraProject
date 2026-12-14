package top.hetaoawa.astra.api;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Locale;
import java.util.Map;

/** Known QQ notices. Nullable fields remain unknown; raw preserves future fields. */
public sealed interface NoticePayload {
  record GroupBotProactiveMsgChange(
      Long timestamp,
      String groupOpenid,
      String botOpenid,
      String opMemberOpenid,
      Boolean allowProactiveMsg,
      Boolean previousAllowProactiveMsg,
      Map<String, Object> raw)
      implements NoticePayload {
    public GroupBotProactiveMsgChange {
      raw = immutableRaw(raw);
    }
  }

  record GroupBotRecvScopeChange(
      Long timestamp,
      String groupOpenid,
      String botOpenid,
      String opMemberOpenid,
      String recvMsgSetting,
      String previousRecvMsgSetting,
      Map<String, Object> raw)
      implements NoticePayload {
    public GroupBotRecvScopeChange {
      raw = immutableRaw(raw);
    }
  }

  record GroupBotPermissionChange(
      Long timestamp,
      String groupOpenid,
      String botOpenid,
      String opMemberOpenid,
      List<BotPermissionChangeItem> changes,
      Map<String, Object> raw)
      implements NoticePayload {
    public GroupBotPermissionChange {
      raw = immutableRaw(raw);
      changes = changes == null ? List.of()
          : changes.stream().filter(Objects::nonNull).toList();
    }
  }

  record GroupMemberRoleChange(
      Long timestamp,
      String groupOpenid,
      String memberOpenid,
      String opMemberOpenid,
      String memberRole,
      String previousMemberRole,
      List<BotPermissionItem> adminPermissions,
      Map<String, Object> raw)
      implements NoticePayload {
    public GroupMemberRoleChange {
      raw = immutableRaw(raw);
      adminPermissions = adminPermissions == null ? List.of()
          : adminPermissions.stream().filter(Objects::nonNull).toList();
    }
  }

  private static Map<String, Object> immutableRaw(Map<String, Object> raw) {
    return raw == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(raw));
  }

  record Guild(
      String id,
      String name,
      String icon,
      String ownerId,
      Integer memberCount,
      Integer maxMembers,
      String description,
      Instant joinedAt,
      String opUserId,
      Map<String, Object> raw)
      implements NoticePayload {}

  record Channel(
      String id,
      String guildId,
      String name,
      Integer type,
      Integer subType,
      Integer position,
      String parentId,
      String ownerId,
      Integer privateType,
      Integer speakPermission,
      String applicationId,
      String permissions,
      String opUserId,
      Map<String, Object> raw)
      implements NoticePayload {}

  record Friend(
      Long timestamp,
      String openid,
      Integer scene,
      String sceneParam,
      UnionAuthor author,
      String shortCode,
      Map<String, Object> raw)
      implements NoticePayload {}

  record UnionAuthor(String unionOpenid, String unionUserAccount, Map<String, Object> raw) {}

  record C2cPermission(Long timestamp, String openid, Map<String, Object> raw)
      implements NoticePayload {}

  record GroupBotState(
      Long timestamp,
      String groupOpenid,
      String opMemberOpenid,
      String unionGroupOpenid,
      Map<String, Object> raw)
      implements NoticePayload {
    public GroupBotState {
      if (unionGroupOpenid == null
          && raw != null
          && raw.get("union_group_openid") instanceof String value) unionGroupOpenid = value;
    }

    public GroupBotState(
        Long timestamp, String groupOpenid, String opMemberOpenid, Map<String, Object> raw) {
      this(timestamp, groupOpenid, opMemberOpenid, null, raw);
    }
  }

  record Interaction(
      String id,
      Integer type,
      String scene,
      Integer chatType,
      Instant timestamp,
      String guildId,
      String channelId,
      String userOpenid,
      String groupOpenid,
      String groupMemberOpenid,
      InteractionData data,
      Integer version,
      String applicationId,
      Map<String, Object> raw)
      implements NoticePayload {
    /** Resolves the scene only when the metadata and target agree. */
    public Scene interactionScene(Scene fallback) {
      Scene named =
          switch (scene == null ? "" : scene.toLowerCase(Locale.ROOT)) {
            case "group" -> Scene.GROUP;
            case "c2c" -> Scene.C2C;
            case "guild" -> Scene.CHANNEL;
            default -> null;
          };
      Scene numbered =
          switch (chatType == null ? -1 : chatType) {
            case 0 -> Scene.CHANNEL;
            case 1 -> Scene.GROUP;
            case 2 -> Scene.C2C;
            default -> null;
          };
      if ((present(scene) && named == null)
          || ((chatType != null || raw != null && raw.get("chat_type") != null) && numbered == null)
          || (named != null && numbered != null && named != numbered)) return Scene.SYSTEM;

      boolean group = present(groupOpenid);
      boolean user = present(userOpenid);
      boolean channel = present(channelId);
      if ((group ? 1 : 0) + (user ? 1 : 0) + (channel ? 1 : 0) != 1) return Scene.SYSTEM;
      Scene target = group ? Scene.GROUP : user ? Scene.C2C : Scene.CHANNEL;
      if ((target != Scene.GROUP && present(groupMemberOpenid))
          || (target != Scene.CHANNEL && present(guildId))) return Scene.SYSTEM;
      return (named == null || named == target) && (numbered == null || numbered == target)
          ? target
          : Scene.SYSTEM;
    }

    /** Returns a scene-specific operator, allowing an older actor of the same identity kind. */
    public Identity actor(ChatRef chat, Identity fallback) {
      Scene source = interactionScene(chat.scene());
      if (source == Scene.SYSTEM) return null;
      String value =
          switch (source) {
            case GROUP -> groupMemberOpenid;
            case C2C -> userOpenid;
            default -> data == null || data.resolved() == null ? null : data.resolved().userId();
          };
      String kind =
          switch (source) {
            case GROUP -> "member_openid";
            case C2C -> "user_openid";
            default -> "guild_user_id";
          };
      if (present(value)) return new Identity(chat.bot(), EntityType.USER, kind, value);
      return fallback != null
              && chat.bot().equals(fallback.bot())
              && fallback.type() == EntityType.USER
              && kind.equals(fallback.kind())
          ? fallback
          : null;
    }

    private static boolean present(String value) {
      return value != null && !value.isBlank();
    }
  }

  record InteractionData(Integer type, Resolved resolved, Map<String, Object> raw) {}

  record Resolved(
      String buttonData,
      String buttonId,
      String userId,
      String featureId,
      String messageId,
      String feedbackOpt,
      Integer checked,
      String action,
      InteractionScene messageScene,
      AuthorizeData authorizeData,
      Map<String, Object> raw) {}

  record InteractionScene(List<String> ext, Map<String, Object> raw) {}

  record AuthorizeData(String optScene, String scope, Map<String, Object> raw) {}

  record Subscription(
      String groupOpenid, String openid, List<SubscriptionResult> result, Map<String, Object> raw)
      implements NoticePayload {}

  record SubscriptionResult(
      Integer templateId,
      String customTemplateId,
      Integer op,
      String subscribeId,
      Long subscribeTs,
      Long updateTs,
      Map<String, Object> raw) {}

  record Reaction(
      String userId,
      String guildId,
      String channelId,
      ReactionTarget target,
      Emoji emoji,
      Map<String, Object> raw)
      implements NoticePayload {}

  record ReactionTarget(String id, Integer type, Map<String, Object> raw) {}

  record Emoji(String id, Integer type, Map<String, Object> raw) {}

  record Audit(
      String auditId,
      String messageId,
      String guildId,
      String channelId,
      Instant auditTime,
      Instant createTime,
      Map<String, Object> raw)
      implements NoticePayload {}

  record Audio(
      String guildId, String channelId, String audioUrl, String text, Map<String, Object> raw)
      implements NoticePayload {}

  record AudioMember(
      String guildId, String channelId, Integer channelType, String userId, Map<String, Object> raw)
      implements NoticePayload {}

  record Forum(
      String guildId,
      String channelId,
      String authorId,
      ThreadInfo threadInfo,
      PostInfo postInfo,
      ReplyInfo replyInfo,
      Map<String, Object> raw)
      implements NoticePayload {}

  record ThreadInfo(
      String threadId, String title, String content, Instant dateTime, Map<String, Object> raw) {}

  record PostInfo(
      String threadId, String postId, String content, Instant dateTime, Map<String, Object> raw) {}

  record ReplyInfo(
      String threadId,
      String postId,
      String replyId,
      String content,
      Instant dateTime,
      Map<String, Object> raw) {}

  record ForumAudit(
      String guildId,
      String channelId,
      String authorId,
      String threadId,
      String postId,
      String replyId,
      Integer type,
      Integer result,
      String errMsg,
      Map<String, Object> raw)
      implements NoticePayload {}
}
