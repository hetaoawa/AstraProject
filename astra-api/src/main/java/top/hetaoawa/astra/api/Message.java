package top.hetaoawa.astra.api;

import java.util.List;
import java.util.Map;

public record Message(
    String id,
    String index,
    String text,
    List<Segment> segments,
    boolean toMe,
    Map<String, Object> raw,
    MessageContent content) {
  public Message(
      String id,
      String index,
      String text,
      List<Segment> segments,
      boolean toMe,
      Map<String, Object> raw) {
    this(id, index, text, segments, toMe, raw, null);
  }

  public String displayText() {
    if (content != null && content.reference() != null) return content.reference().displayText();
    if (content != null && content.merged() != null) return content.merged().displayText();
    if (content != null && content.parallel() != null && !content.parallel().msgNodes().isEmpty())
      return content.parallel().msgNodes().stream()
              .map(MessageContent.Element::displayText)
              .collect(java.util.stream.Collectors.joining("\n"))
          + (text.isBlank() ? "" : "\n" + text);
    return text;
  }

  /**
   * Returns a preview bounded by UTF-16 code units. A complete structured display takes precedence
   * over the received text. A zero budget yields an empty preview.
   */
  public Preview preview(int maxUtf16Units) {
    if (maxUtf16Units < 0) throw new IllegalArgumentException("Negative preview budget");
    boolean parsedComplete = content != null && content.hasCompleteDisplay();
    String source = parsedComplete ? displayText() : text;
    int originalLength = source.length();
    if (originalLength <= maxUtf16Units)
      return new Preview(source, originalLength, originalLength, false, parsedComplete);

    String ellipsis = "...".substring(0, Math.min(maxUtf16Units, 3));
    int end = maxUtf16Units - ellipsis.length();
    if (end > 0
        && Character.isHighSurrogate(source.charAt(end - 1))
        && Character.isLowSurrogate(source.charAt(end))) end--;
    return new Preview(
        source.substring(0, end) + ellipsis,
        originalLength,
        end + ellipsis.length(),
        true,
        parsedComplete);
  }

  /** Lengths count UTF-16 units. {@code parsedComplete} is true when using the structured display. */
  public record Preview(
      String text, int originalLength, int previewLength, boolean truncated, boolean parsedComplete) {}

  public Message {
    index = index == null ? "" : index;
    text = text == null ? "" : text;
    segments = segments == null ? List.of() : List.copyOf(segments);
    raw =
        raw == null
            ? Map.of()
            : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(raw));
  }

  public record Segment(String type, Map<String, Object> data) {
    public Segment {
      data = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(data));
    }
  }
}
