package top.hetaoawa.astra.api;

import static top.hetaoawa.astra.api.GroupJoinRequest.*;

import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/** Mute settings as reported by QQ at the given observation time. */
public record GroupMuteSnapshot(
    String groupOpenid,
    GlobalRule globalRule,
    List<MemberMuteState> members,
    Instant observedAt,
    String source) {
  public static final String OPERATION = "v2_groups_group_openid_restrict_chat_setting.get";

  public GroupMuteSnapshot {
    members = members == null ? List.of() : List.copyOf(members);
  }

  public record GlobalRule(
      String mode, List<ScheduleRule> scheduleRules, List<RecurringRule> recurringRules) {
    public GlobalRule {
      scheduleRules = scheduleRules == null ? List.of() : List.copyOf(scheduleRules);
      recurringRules = recurringRules == null ? List.of() : List.copyOf(recurringRules);
    }
  }

  public record ScheduleRule(String taskId, Instant startAt, Instant endAt, Boolean enabled) {}

  /** The platform expresses recurring times in Asia/Shanghai. */
  public record RecurringRule(
      String taskId,
      List<Integer> weekdays,
      LocalTime startTime,
      LocalTime endTime,
      Boolean enabled) {
    public RecurringRule {
      weekdays = weekdays == null ? List.of() : List.copyOf(weekdays);
    }
  }

  public record MemberMuteState(
      String memberOpenid, Instant muteExpireAt, String username, String unionOpenid) {}

  public static GroupMuteSnapshot from(String group, Map<String, Object> data, Instant observedAt) {
    if (data == null) data = Map.of();
    return new GroupMuteSnapshot(
        group,
        data.get("global_rule") instanceof Map<?, ?> rule ? global(object(rule)) : null,
        objects(data.get("members")).stream()
            .map(
                row ->
                    new MemberMuteState(
                        field(row, "member_openid"),
                        time(row.get("mute_expire_at")),
                        field(row, "username"),
                        field(row, "union_openid")))
            .toList(),
        observedAt,
        OPERATION);
  }

  private static GlobalRule global(Map<String, Object> rule) {
    return new GlobalRule(
        field(rule, "mode"),
        objects(rule.get("schedule_rules")).stream()
            .map(
                row ->
                    new ScheduleRule(
                        field(row, "task_id"),
                        time(row.get("start_at")),
                        time(row.get("end_at")),
                        bool(row.get("enabled"))))
            .toList(),
        objects(rule.get("recurring_rules")).stream()
            .map(
                row ->
                    new RecurringRule(
                        field(row, "task_id"),
                        weekdays(row.get("weekdays")),
                        localTime(field(row, "start_time")),
                        localTime(field(row, "end_time")),
                        bool(row.get("enabled"))))
            .toList());
  }

  private static List<Integer> weekdays(Object raw) {
    return raw instanceof List<?> list
        ? list.stream().filter(Number.class::isInstance).map(v -> ((Number) v).intValue()).toList()
        : List.of();
  }

  private static LocalTime localTime(String value) {
    if (value == null) return null;
    try {
      return LocalTime.parse(value);
    } catch (DateTimeParseException error) {
      return null;
    }
  }
}
