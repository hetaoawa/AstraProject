package top.hetaoawa.astra.api;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** All currently documented GROUP_JOIN_REQUEST fields; absent values remain unknown. */
public record GroupJoinRequest(
    String groupOpenid,
    String joinRequestId,
    String riskTips,
    String unionOpenid,
    String memberOpenid,
    String username,
    Instant applyAt,
    String applySource,
    String invitedBy,
    Boolean bot,
    Verification verifyInfo,
    AutoApproved autoApproved,
    PlatformMember applicant,
    PlatformMember inviter,
    PlatformMember operator,
    Map<String, Object> raw) {
  public GroupJoinRequest {
    // Old archived events could contain an inviter inferred from invited_by alone.
    if (!"invited".equals(applySource) || invitedBy == null || invitedBy.isBlank()) inviter = null;
  }

  BotId sourceBot() {
    for (var member : new PlatformMember[] {applicant, inviter, operator})
      if (member != null && member.identity() != null) return member.identity().bot();
    return null;
  }

  /** Decodes both QQ's webhook and pending-list item. The list supplies the group context. */
  public static GroupJoinRequest from(BotId bot, String groupOpenid, Map<String, Object> raw) {
    if (raw == null) raw = Map.of();
    String group = field(raw, "group_openid");
    if (groupOpenid != null && group != null && !groupOpenid.equals(group))
      throw new IllegalArgumentException("Join request belongs to a different group");
    String source = field(raw, "apply_source");
    String invitedBy = field(raw, "invited_by");
    var operator = object(raw.get("op_user"));
    var auto = object(raw.get("auto_approved"));
    var verify = object(raw.get("verify_info"));
    return new GroupJoinRequest(
        group == null || group.isBlank() ? groupOpenid : group,
        field(raw, "join_request_id"),
        field(raw, "risk_tips"),
        field(raw, "union_openid"),
        field(raw, "member_openid"),
        field(raw, "username"),
        time(raw.get("apply_at")),
        source,
        invitedBy,
        bool(raw.get("bot")),
        raw.get("verify_info") instanceof Map<?, ?>
            ? new Verification(
                field(verify, "method"),
                field(verify, "verify_message"),
                objects(verify.get("review_qa_list")).stream()
                    .map(row -> new ReviewQA(field(row, "question"), field(row, "answer")))
                    .toList())
            : null,
        auto.isEmpty() ? null : new AutoApproved(field(auto, "strategy_id"), auto),
        member(bot, raw),
        "invited".equals(source) ? member(bot, invitedBy) : null,
        operator.isEmpty() ? member(bot, field(raw, "op_member_openid")) : member(bot, operator),
        raw);
  }

  private static PlatformMember member(BotId bot, String openid) {
    return openid == null || openid.isBlank() ? null : member(bot, Map.of("member_openid", openid));
  }

  private static PlatformMember member(BotId bot, Map<String, Object> raw) {
    if (raw.isEmpty()) return null;
    String id = field(raw, "member_openid");
    if (id == null || id.isBlank()) id = field(raw, "id");
    return new PlatformMember(
        bot == null || id == null || id.isBlank()
            ? null
            : new Identity(bot, EntityType.USER, "member_openid", id),
        field(raw, "id"),
        field(raw, "username"),
        field(raw, "avatar"),
        bool(raw.get("bot")),
        bool(raw.get("is_you")),
        field(raw, "scope"),
        field(raw, "union_openid"),
        field(raw, "union_user_account"),
        field(raw, "user_openid"),
        field(raw, "member_openid"),
        field(raw, "member_role"),
        null,
        List.of(),
        null,
        field(raw, "member_nickname"),
        raw);
  }

  static String field(Map<String, Object> raw, String key) {
    Object value = raw.get(key);
    return value == null ? null : value.toString();
  }

  static Boolean bool(Object value) {
    return value instanceof Boolean b ? b : null;
  }

  static Instant time(Object value) {
    if (value == null) return null;
    try {
      return OffsetDateTime.parse(value.toString()).toInstant();
    } catch (DateTimeParseException error) {
      return null;
    }
  }

  static Map<String, Object> object(Object value) {
    var result = new LinkedHashMap<String, Object>();
    if (value instanceof Map<?, ?> map)
      map.forEach(
          (key, item) -> {
            if (key instanceof String field) result.put(field, item);
          });
    return result;
  }

  static List<Map<String, Object>> objects(Object value) {
    return value instanceof List<?> list
        ? list.stream().filter(Map.class::isInstance).map(GroupJoinRequest::object).toList()
        : List.of();
  }

  public record Verification(String method, String verifyMessage, List<ReviewQA> reviewQaList) {
    public Verification {
      reviewQaList = reviewQaList == null ? List.of() : List.copyOf(reviewQaList);
    }
  }

  public record ReviewQA(String question, String answer) {}

  public record AutoApproved(String strategyId, Map<String, Object> raw) {}
}
