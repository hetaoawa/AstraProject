package top.hetaoawa.astra.api;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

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

  boolean hasCompleteDisplay() {
    if (reference != null)
      return reference.replyText() != null && hasCompleteElements(reference.elements);
    if (merged != null)
      return merged.formatted() == null
          ? hasCompleteElements(merged.elements)
          : merged.formatted().complete();
    return parallel != null && hasCompleteElements(parallel.msgNodes());
  }

  private static boolean hasCompleteElements(List<Element> elements) {
    return !elements.isEmpty() && elements.stream().allMatch(Element::hasCompleteDisplay);
  }

  public enum SenderEvidenceKind {
    SCENE_OPENID,
    STRUCTURED_DISPLAY,
    TEXT_DISPLAY,
    UNKNOWN
  }

  /** Identity is populated for explicit scene OpenIDs. A display name may accompany any author. */
  public record SenderEvidence(SenderEvidenceKind kind, Identity identity, String displayName) {}

  private static String displayName(String... names) {
    for (String name : names) if (name != null && !name.isBlank()) return name;
    return null;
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

    /** Uses only author fields supplied for this node. */
    public SenderEvidence senderEvidence() {
      if (author == null) return new SenderEvidence(SenderEvidenceKind.UNKNOWN, null, null);
      String name = displayName(author.memberNickname(), author.nick(), author.username());
      Identity identity = author.identity();
      if (identity != null
          && (identity.kind().equals("member_openid") || identity.kind().equals("user_openid"))
          && identity.value().equals(author.raw().get(identity.kind())))
        return new SenderEvidence(SenderEvidenceKind.SCENE_OPENID, identity, name);
      return new SenderEvidence(
          name != null || displayName(author.avatar()) != null
              ? SenderEvidenceKind.STRUCTURED_DISPLAY
              : SenderEvidenceKind.UNKNOWN,
          null,
          name);
    }

    private boolean hasCompleteDisplay() {
      if (formatted != null) return formatted.complete();
      if (!elements.isEmpty()) return hasCompleteElements(elements);
      if (messageType != null && (messageType == 101 || messageType == 102 || messageType == 103))
        return false;
      return (content != null && !content.isEmpty())
          || !attachments.isEmpty()
          || ark != null
          || (raw != null && raw.get("content") instanceof String);
    }

    public String displayText() {
      if (formatted != null) return formatted.displayText();
      String text = content == null ? "" : content;
      if (text.isBlank() && (!attachments.isEmpty() || ark != null)) {
        var summaries = new StringJoiner(" ");
        for (Attachment attachment : attachments) {
          String mime = attachment.contentType();
          String type = mime == null ? "" : mime.split("/", 2)[0];
          String label =
              switch (type) {
                case "image" -> "图片";
                case "video" -> "视频";
                case "audio", "voice" -> "语音";
                default -> "附件";
              };
          summaries.add(summary(label, attachment.filename()));
        }
        if (ark != null) {
          String title = ark.fields() == null ? null : ark.title();
          summaries.add(summary("卡片", title == null || title.isBlank() ? ark.prompt() : title));
        }
        text = summaries.toString();
      }
      if (elements.isEmpty()) return text;
      String nested =
          elements.stream()
              .map(Element::displayText)
              .collect(java.util.stream.Collectors.joining("\n"));
      return java.util.Objects.equals(messageType, 103)
          ? nested
                  .lines()
                  .map(line -> "> " + line)
                  .collect(java.util.stream.Collectors.joining("\n"))
              + (text.isBlank() ? "" : "\n" + text)
          : nested + (text.isBlank() ? "" : "\n" + text);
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
      if (formatted != null) return formatted.displayText();
      if (elements.isEmpty()) return originalBody;
      return elements.stream()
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

  public record FormattedAttachment(
      int ordinal,
      String typeLabel,
      String filename,
      String dimensions,
      String sizeText,
      String url,
      String raw) {
    public String displayText() {
      if (typeLabel == null) return "[附件]";
      return switch (typeLabel) {
        case "图片", "视频", "文件", "语音", "音频", "表情" -> summary(typeLabel, filename);
        default -> "[附件]";
      };
    }
  }

  private static String summary(String label, String title) {
    return "[" + label + (title == null || title.isBlank() ? "" : ": " + title) + "]";
  }

  public record FormattedEntry(
      int ordinal,
      String content,
      String senderName,
      String messageTypeLabel,
      boolean mergedRecord,
      List<FormattedEntry> related,
      List<FormattedAttachment> attachments,
      String original,
      boolean complete) {
    public FormattedEntry {
      related = List.copyOf(related);
      attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    public FormattedEntry(
        int ordinal,
        String content,
        String senderName,
        String messageTypeLabel,
        boolean mergedRecord,
        List<FormattedEntry> related,
        String original,
        boolean complete) {
      this(
          ordinal, content, senderName, messageTypeLabel, mergedRecord, related, List.of(), original,
          complete);
    }

    public SenderEvidence senderEvidence() {
      String name = displayName(senderName);
      return new SenderEvidence(
          name == null ? SenderEvidenceKind.UNKNOWN : SenderEvidenceKind.TEXT_DISPLAY, null, name);
    }

    public String displayText() {
      var body = new StringJoiner("\n");
      if (content != null && !content.isBlank()) body.add(content);
      for (FormattedAttachment attachment : attachments) body.add(attachment.displayText());
      String sender = senderName == null || senderName.isBlank() ? "" : senderName + ":";
      if (related.isEmpty()) {
        String text = body.length() == 0 ? "[空消息]" : body.toString();
        return sender.isEmpty() ? text : sender + " " + text;
      }
      String nested =
          related.stream()
              .map(FormattedEntry::displayText)
              .flatMap(String::lines)
              .map(line -> "    " + line)
              .collect(java.util.stream.Collectors.joining("\n"));
      if (body.length() == 0) return sender.isEmpty() ? nested : sender + "\n" + nested;
      return (sender.isEmpty() ? "" : sender + " ") + body + "\n" + nested;
    }
  }
}
