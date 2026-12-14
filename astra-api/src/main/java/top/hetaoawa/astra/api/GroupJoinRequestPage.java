package top.hetaoawa.astra.api;

import java.util.List;

/** A page of pending requests. An empty cursor indicates the last page. */
public record GroupJoinRequestPage(List<GroupJoinRequest> items, String nextCursor) {
  public GroupJoinRequestPage {
    items = items == null ? List.of() : List.copyOf(items);
    nextCursor = nextCursor == null ? "" : nextCursor;
  }
}
