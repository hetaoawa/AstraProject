package top.hetaoawa.astra.api;

import static top.hetaoawa.astra.api.GroupJoinRequest.*;

import java.time.Instant;
import java.util.*;

/** QQ's observation of this bot in a specific group. */
public record BotGroupState(
    String groupOpenid,
    String memberOpenid,
    String memberRole,
    Instant joinedAt,
    Boolean allowProactiveMsg,
    String recvMsgSetting,
    Instant observedAt,
    String source,
    List<BotPermissionItem> adminPermissions) {
  public BotGroupState {
    adminPermissions = adminPermissions == null ? List.of()
        : adminPermissions.stream().filter(Objects::nonNull).toList();
  }

  public BotGroupState(String groupOpenid, String memberOpenid, String memberRole, Instant joinedAt,
      Boolean allowProactiveMsg, String recvMsgSetting, Instant observedAt, String source) {
    this(groupOpenid, memberOpenid, memberRole, joinedAt, allowProactiveMsg, recvMsgSetting,
        observedAt, source, List.of());
  }

  public static final String OPERATION = "v2_groups_group_openid_bot_state.get";

  public static BotGroupState from(String group, Map<String, Object> data, Instant observedAt) {
    if (data == null) data = Map.of();
    return new BotGroupState(
        group,
        data.get("member_openid") instanceof String id ? id : null,
        field(data, "member_role"),
        time(data.get("joined_at")),
        bool(data.get("allow_proactive_msg")),
        field(data, "recv_msg_setting"),
        observedAt,
        OPERATION,
        objects(data.get("admin_permissions")).stream()
            .filter(row -> row.get("permission") instanceof String name && !name.isBlank())
            .map(row -> new BotPermissionItem(field(row, "permission"), bool(row.get("group_authorized"))))
            .toList());
  }
}
