package top.hetaoawa.astra.api;

import java.time.Instant;
import java.util.Map;

/** Operator is unknown unless the platform explicitly identifies one. */
public record MemberChange(
    Kind kind,
    String groupOpenid,
    String guildId,
    String userOpenid,
    Instant timestamp,
    PlatformMember target,
    PlatformMember operator,
    String joinRequestId,
    GroupJoinRequest.Verification verifyInfo,
    String unionGroupOpenid,
    Map<String, Object> raw,
    PlatformMember inviter) {
  public MemberChange {
    if (unionGroupOpenid == null
        && raw != null
        && raw.get("union_group_openid") instanceof String value) unionGroupOpenid = value;
    if (raw != null)
      raw = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(raw));
  }

  public MemberChange(
      Kind kind,
      String groupOpenid,
      String guildId,
      String userOpenid,
      Instant timestamp,
      PlatformMember target,
      PlatformMember operator,
      String joinRequestId,
      GroupJoinRequest.Verification verifyInfo,
      String unionGroupOpenid,
      Map<String, Object> raw) {
    this(
        kind,
        groupOpenid,
        guildId,
        userOpenid,
        timestamp,
        target,
        operator,
        joinRequestId,
        verifyInfo,
        unionGroupOpenid,
        raw,
        null);
  }

  public String applySource() {
    return raw == null ? null : GroupJoinRequest.field(raw, "apply_source");
  }

  public String invitedBy() {
    return raw == null ? null : GroupJoinRequest.field(raw, "invited_by");
  }

  public MemberChange(
      Kind kind,
      String groupOpenid,
      String guildId,
      String userOpenid,
      Instant timestamp,
      PlatformMember target,
      PlatformMember operator,
      String joinRequestId,
      GroupJoinRequest.Verification verifyInfo,
      Map<String, Object> raw) {
    this(
        kind,
        groupOpenid,
        guildId,
        userOpenid,
        timestamp,
        target,
        operator,
        joinRequestId,
        verifyInfo,
        null,
        raw);
  }

  public enum Kind {
    JOINED,
    LEFT,
    UPDATED
  }
}
