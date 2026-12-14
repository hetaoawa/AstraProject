package top.hetaoawa.astra.api;

import static top.hetaoawa.astra.api.GroupJoinRequest.*;

import java.time.Instant;
import java.util.*;

public record GroupAnnouncement(
    String content,
    Instant publishTime,
    Boolean pinned,
    String publisherOpenid,
    String publisherName,
    Integer readCount,
    List<String> images,
    String type) {
  public GroupAnnouncement {
    images = images == null ? List.of()
        : images.stream().filter(s -> s != null && !s.isBlank()).toList();
  }

  static GroupAnnouncement from(Map<String, Object> row) {
    Object count = row.get("read_count");
    Integer reads = count instanceof Integer n ? n : null;
    if (count instanceof Long n && n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE)
      reads = n.intValue();
    return new GroupAnnouncement(
        field(row, "content"),
        time(row.get("publish_time")),
        bool(row.get("pinned")),
        field(row, "publisher_openid"),
        field(row, "publisher_name"),
        reads,
        row.get("images") instanceof List<?> urls
            ? urls.stream().filter(String.class::isInstance).map(String.class::cast).toList()
            : List.of(),
        field(row, "type"));
  }
}
