package top.hetaoawa.astra.qq;

import java.time.*;
import java.util.*;
import top.hetaoawa.astra.api.*;

final class QqMemberEvents {
  static GroupJoinRequest request(BotId bot, Map<String, Object> raw) {
    return GroupJoinRequest.from(bot, null, raw);
  }

  static MemberChange change(
      BotId bot, Scene scene, String type, Map<String, Object> raw, Instant timestamp) {
    if (type.equals("GROUP_MEMBER_ROLE_CHANGE")) {
      // This notice identifies both parties exclusively by their group member openids.
      var target = new LinkedHashMap<String, Object>();
      target.put("member_openid", raw.get("member_openid"));
      target.put("member_role", raw.get("member_role"));
      return new MemberChange(
          MemberChange.Kind.UPDATED,
          string(raw, "group_openid"),
          null,
          null,
          timestamp,
          raw.get("member_openid") instanceof String id && !id.isBlank()
              ? QqMessageParser.member(bot, Scene.GROUP, target, Map.of())
              : null,
          member(bot, Scene.GROUP, string(raw, "op_member_openid")),
          null,
          null,
          null,
          raw,
          null);
    }
    var user = QqJson.object(raw.get("user"));
    if (scene == Scene.GROUP) {
      user = new LinkedHashMap<>(user);
      user.putAll(raw);
      if (QqJson.string(user.get("member_openid")).isBlank()
          && !QqJson.string(raw.get("group_member_openid")).isBlank())
        user.put("member_openid", raw.get("group_member_openid"));
    }
    var target = QqMessageParser.member(bot, scene, user, raw);
    return new MemberChange(
        type.endsWith("ADD")
            ? MemberChange.Kind.JOINED
            : type.endsWith("REMOVE") ? MemberChange.Kind.LEFT : MemberChange.Kind.UPDATED,
        string(raw, "group_openid"),
        string(raw, "guild_id"),
        string(raw, "user_openid"),
        timestamp,
        target,
        operator(bot, scene, raw),
        string(raw, "join_request_id"),
        verification(raw.get("verify_info")),
        string(raw, "union_group_openid"),
        raw,
        "invited".equals(string(raw, "apply_source"))
            ? member(bot, scene, string(raw, "invited_by"))
            : null);
  }

  private static PlatformMember operator(BotId bot, Scene scene, Map<String, Object> raw) {
    var op = QqJson.object(raw.get("op_user"));
    if (!op.isEmpty()) return QqMessageParser.member(bot, scene, op, Map.of());
    String id = scene == Scene.GROUP ? string(raw, "op_member_openid") : string(raw, "op_user_id");
    return member(bot, scene, id);
  }

  private static PlatformMember member(BotId bot, Scene scene, String id) {
    if (id == null || id.isBlank()) return null;
    return QqMessageParser.member(
        bot, scene, Map.of(scene == Scene.GROUP ? "member_openid" : "id", id), Map.of());
  }

  private static GroupJoinRequest.Verification verification(Object value) {
    if (!(value instanceof Map<?, ?>)) return null;
    var raw = QqJson.object(value);
    var qa = new ArrayList<GroupJoinRequest.ReviewQA>();
    if (raw.get("review_qa_list") instanceof List<?> list)
      for (Object item : list) {
        var row = QqJson.object(item);
        qa.add(new GroupJoinRequest.ReviewQA(string(row, "question"), string(row, "answer")));
      }
    return new GroupJoinRequest.Verification(
        string(raw, "method"), string(raw, "verify_message"), qa);
  }

  private static String string(Map<String, Object> raw, String field) {
    return raw.get(field) == null ? null : QqJson.string(raw.get(field));
  }

}
