package top.hetaoawa.astra.api;

import java.util.List;
import java.util.Map;

public record MessageContent(
    Integer messageType,
    PlatformMember author,
    List<PlatformMember> mentions,
    List<Attachment> attachments,
    Ark ark,
    List<Element> elements,
    Reference reference,
    Merged merged,
    SceneContext sceneContext,
    Parallel parallel,
    Metadata metadata,
    List<Embed> embeds,
    MessagePayload.Ark channelArk) {
  public MessageContent {
    mentions = mentions == null ? List.of() : List.copyOf(mentions);
    attachments = attachments == null ? List.of() : List.copyOf(attachments);
    elements = elements == null ? List.of() : List.copyOf(elements);
    embeds = embeds == null ? List.of() : List.copyOf(embeds);
  }

  public record Metadata(
      String groupId,
      String groupOpenid,
      String guildId,
      String channelId,
      java.time.Instant timestamp,
      java.time.Instant editedTimestamp,
      Boolean mentionEveryone,
      Long seq,
      String seqInChannel,
      String srcGuildId,
      String unionGroupOpenid,
      Map<String, Object> raw) {
    public Metadata {
      if (unionGroupOpenid == null
          && raw != null
          && raw.get("union_group_openid") instanceof String value) unionGroupOpenid = value;
    }

    public Metadata(
        String groupId,
        String groupOpenid,
        String guildId,
        String channelId,
        java.time.Instant timestamp,
        java.time.Instant editedTimestamp,
        Boolean mentionEveryone,
        Long seq,
        String seqInChannel,
        String srcGuildId,
        Map<String, Object> raw) {
      this(
          groupId,
          groupOpenid,
          guildId,
          channelId,
          timestamp,
          editedTimestamp,
          mentionEveryone,
          seq,
          seqInChannel,
          srcGuildId,
          raw != null && raw.get("union_group_openid") instanceof String value ? value : null,
          raw);
    }

    /**
     * @deprecated Duplicates {@link Message#raw()}. Use {@link Message#raw()} instead.
     */
    @Deprecated(since = "0.1.2", forRemoval = true)
    @Override
    public Map<String, Object> raw() {
      return raw;
    }
  }

  public record Embed(
      String title,
      String prompt,
      Thumbnail thumbnail,
      List<EmbedField> fields,
      Map<String, Object> raw) {}

  public record Thumbnail(String url, Map<String, Object> raw) {}

  public record EmbedField(String name, Map<String, Object> raw) {}

  public record Attachment(
      String url,
      String filename,
      Integer width,
      Integer height,
      Long size,
      String contentType,
      String voiceWavUrl,
      String asrReferText,
      Map<String, Object> raw) {}

  public record Ark(
      String prompt,
      String arkType,
      String arkName,
      Map<String, Object> fields,
      Map<String, Object> raw) {
    public String title() {
      return field("title");
    }

    public String description() {
      return field("desc");
    }

    public String jumpUrl() {
      return field("jump_url");
    }

    public String preview() {
      return field("preview");
    }

    public String source() {
      return field("source");
    }

    public String sourceLogo() {
      return field("source_logo");
    }

    public String nickname() {
      return field("nickname");
    }

    public String avatar() {
      return field("avatar");
    }

    public String address() {
      return field("address");
    }

    private String field(String key) {
      return fields.get(key) instanceof String value ? value : null;
    }
  }

  public record SceneContext(
      String source,
      List<String> ext,
      MessageIndex messageIndex,
      MessageIndex referenceIndex,
      String authToken) {
    /**
     * Preserves values containing '=' and exposes future scene extensions without a model update.
     */
    public Map<String, String> extensions() {
      var result = new java.util.LinkedHashMap<String, String>();
      for (String entry : ext) {
        int separator = entry.indexOf('=');
        if (separator > 0)
          result.putIfAbsent(entry.substring(0, separator), entry.substring(separator + 1));
      }
      return java.util.Collections.unmodifiableMap(result);
    }
  }

  public record Parallel(List<Element> msgNodes, Map<String, Object> raw) {
    public Parallel {
      msgNodes = List.copyOf(msgNodes);
    }

    /**
     * @deprecated Duplicates {@link Message#raw()} or {@code parallel_message} inside it. Use
     *     {@link #msgNodes()} or {@link Message#raw()} instead.
     */
    @Deprecated(since = "0.1.2", forRemoval = true)
    @Override
    public Map<String, Object> raw() {
      return raw;
    }
  }

  public record Element(
      MessageIndex index,
      PlatformMember author,
      Integer messageType,
      String content,
      List<Attachment> attachments,
      Ark ark,
      List<Element> elements,
      FormattedBody formatted,
      Map<String, Object> raw) {
    public Element {
      attachments = List.copyOf(attachments);
      elements = List.copyOf(elements);
    }

    public String displayText() {
      if (formatted != null) return formatted.displayText();
      if (elements.isEmpty()) return content;
      String nested =
          elements.stream()
              .map(Element::displayText)
              .collect(java.util.stream.Collectors.joining("\n"));
      return java.util.Objects.equals(messageType, 103)
          ? nested
                  .lines()
                  .map(line -> "> " + line)
                  .collect(java.util.stream.Collectors.joining("\n"))
              + (content.isBlank() ? "" : "\n" + content)
          : nested + (content.isBlank() ? "" : "\n" + content);
    }
  }

  public record Reference(
      MessageIndex index,
      String messageId,
      Boolean ignoreGetMessageError,
      String replyText,
      List<Element> elements,
      String formattedBody) {
    public Reference {
      elements = List.copyOf(elements);
    }

    /**
     * @deprecated Duplicates {@link MessageContent#elements()}. Use {@link
     *     MessageContent#elements()} instead.
     */
    @Deprecated(since = "0.1.2", forRemoval = true)
    @Override
    public List<Element> elements() {
      return elements;
    }

    public String displayText() {
      String quoted =
          elements.stream()
              .map(Element::displayText)
              .collect(java.util.stream.Collectors.joining("\n"));
      return quoted.isEmpty()
          ? replyText
          : quoted
                  .lines()
                  .map(line -> "> " + line)
                  .collect(java.util.stream.Collectors.joining("\n"))
              + (replyText.isBlank() ? "" : "\n" + replyText);
    }
  }

  public record Merged(List<Element> elements, FormattedBody formatted, String originalBody) {
    public Merged {
      elements = List.copyOf(elements);
    }

    /**
     * @deprecated Duplicates {@link MessageContent#elements()}. Use {@link
     *     MessageContent#elements()} instead.
     */
    @Deprecated(since = "0.1.2", forRemoval = true)
    @Override
    public List<Element> elements() {
      return elements;
    }

    public String displayText() {
      return formatted != null
          ? formatted.displayText()
          : elements.stream()
              .map(Element::displayText)
              .collect(java.util.stream.Collectors.joining("\n"));
    }
  }

  public record FormattedBody(
      String original, String title, List<FormattedEntry> entries, boolean complete) {
    public FormattedBody {
      entries = List.copyOf(entries);
    }

    public String displayText() {
      return complete
          ? entries.stream()
              .map(e -> e.ordinal() + ". " + e.displayText())
              .collect(java.util.stream.Collectors.joining("\n"))
          : original;
    }
  }

  public record FormattedEntry(
      int ordinal,
      String content,
      String senderName,
      String messageTypeLabel,
      boolean mergedRecord,
      List<FormattedEntry> related,
      String original,
      boolean complete) {
    public FormattedEntry {
      related = List.copyOf(related);
    }

    public String displayText() {
      String text = (senderName == null ? "" : senderName + ": ") + content;
      if (related.isEmpty()) return text;
      String nested =
          related.stream()
              .map(FormattedEntry::displayText)
              .collect(java.util.stream.Collectors.joining("\n"));
      return text
          + "\n"
          + nested
              .lines()
              .map(line -> "    " + line)
              .collect(java.util.stream.Collectors.joining("\n"));
    }
  }
}
