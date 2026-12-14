package top.hetaoawa.astra.api;

import java.util.List;

/** A page of announcements in server order. An empty cursor indicates the last page. */
public record GroupAnnouncementPage(List<GroupAnnouncement> items, String nextCursor) {
  public GroupAnnouncementPage {
    items = items == null ? List.of() : List.copyOf(items);
    nextCursor = nextCursor == null || nextCursor.isBlank() ? "" : nextCursor;
  }
}
