package top.hetaoawa.astra.runtime;

import java.util.*;
import java.util.function.*;
import java.util.regex.Pattern;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.api.History.MessageRecord;
import top.hetaoawa.astra.api.Message.Segment;
import top.hetaoawa.astra.api.MessageContent.*;

@SuppressWarnings("removal")
final class MediaRkeyProjector {
  private static final Set<String> RESOURCE_SEGMENTS =
      Set.of(
          "attachments",
          "attachment",
          "image",
          "audio",
          "voice",
          "video",
          "file",
          "msg_elements",
          "parallel_message",
          "msg_nodes");
  private final MediaRkeyCache.Snapshot snapshot;

  MediaRkeyProjector(MediaRkeyCache.Snapshot snapshot) {
    this.snapshot = snapshot;
  }

  private String url(String value) {
    return MediaRkey.replace(value, snapshot);
  }

  static <T> List<T> map(List<T> source, UnaryOperator<T> transform) {
    ArrayList<T> copy = null;
    for (int i = 0; i < source.size(); i++) {
      T item = source.get(i), next = transform.apply(item);
      if (next != item) {
        if (copy == null) copy = new ArrayList<>(source);
        copy.set(i, next);
      }
    }
    return copy == null ? source : Collections.unmodifiableList(copy);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> raw(Map<String, Object> source) {
    return (Map<String, Object>) deep(source, 0);
  }

  @SuppressWarnings("unchecked")
  private Object deep(Object value, int depth) {
    if (depth >= 256) return value;
    if (value instanceof List<?> list)
      return map((List<Object>) list, item -> deep(item, depth + 1));
    if (value instanceof Map<?, ?> source) {
      Map<Object, Object> copy = null;
      for (var entry : source.entrySet()) {
        if (!(entry.getKey() instanceof String field)) continue;
        Object next =
            switch (field) {
              case "url", "voice_wav_url" ->
                  entry.getValue() instanceof String s ? url(s) : entry.getValue();
              case "attachments", "msg_elements", "parallel_message", "msg_nodes" ->
                  deep(entry.getValue(), depth + 1);
              default -> entry.getValue();
            };
        if (next != entry.getValue()) {
          if (copy == null) copy = new LinkedHashMap<>(source);
          copy.put(entry.getKey(), next);
        }
      }
      return copy == null ? value : Collections.unmodifiableMap(copy);
    }
    return value;
  }

  MessageRecord project(MessageRecord v) {
    if (v == null) return v;
    var eligible = snapshot.at(v.occurredAt());
    if (eligible.empty()) return v;
    var projector = eligible == snapshot ? this : new MediaRkeyProjector(eligible);
    var message = projector.message(v.message());
    return message == v.message()
        ? v
        : new MessageRecord(
            v.chat(),
            v.actor(),
            message,
            v.occurredAt(),
            v.outgoing(),
            v.recalled(),
            v.recalledAt(),
            v.processingState(),
            v.recordKey(),
            v.recallSources());
  }

  private Message message(Message v) {
    if (v == null) return v;
    var segments = map(v.segments(), this::segment);
    var raw = raw(v.raw());
    var content = content(v.content());
    return segments == v.segments() && raw == v.raw() && content == v.content()
        ? v
        : new Message(v.id(), v.index(), v.text(), segments, v.toMe(), raw, content);
  }

  private Segment segment(Segment v) {
    if (v == null) return v;
    if (v.type() == null || !RESOURCE_SEGMENTS.contains(v.type())) return v;
    var data = raw(v.data());
    return data == v.data() ? v : new Segment(v.type(), data);
  }

  private MessageContent content(MessageContent v) {
    if (v == null) return v;
    var attachments = map(v.attachments(), this::attachment);
    var elements = map(v.elements(), item -> element(item, 0));
    var reference = reference(v.reference());
    var merged = merged(v.merged());
    var parallel = parallel(v.parallel());
    var metadata = metadata(v.metadata());
    return attachments == v.attachments()
            && elements == v.elements()
            && reference == v.reference()
            && merged == v.merged()
            && parallel == v.parallel()
            && metadata == v.metadata()
        ? v
        : new MessageContent(
            v.messageType(),
            v.author(),
            v.mentions(),
            attachments,
            v.ark(),
            elements,
            reference,
            merged,
            v.sceneContext(),
            parallel,
            metadata,
            v.embeds(),
            v.channelArk());
  }

  private Attachment attachment(Attachment v) {
    if (v == null) return v;
    var url = url(v.url());
    var voiceWavUrl = url(v.voiceWavUrl());
    var raw = raw(v.raw());
    return url == v.url() && voiceWavUrl == v.voiceWavUrl() && raw == v.raw()
        ? v
        : new Attachment(
            url,
            v.filename(),
            v.width(),
            v.height(),
            v.size(),
            v.contentType(),
            voiceWavUrl,
            v.asrReferText(),
            raw);
  }

  private Element element(Element v, int depth) {
    if (v == null || depth > 64) return v;
    var attachments = map(v.attachments(), this::attachment);
    var elements = map(v.elements(), item -> element(item, depth + 1));
    var formatted = formatted(v.formatted());
    var raw = raw(v.raw());
    return attachments == v.attachments()
            && elements == v.elements()
            && formatted == v.formatted()
            && raw == v.raw()
        ? v
        : new Element(
            v.index(),
            v.author(),
            v.messageType(),
            v.content(),
            attachments,
            v.ark(),
            elements,
            formatted,
            raw);
  }

  private Parallel parallel(Parallel v) {
    if (v == null) return v;
    var msgNodes = map(v.msgNodes(), item -> element(item, 0));
    var raw = raw(v.raw());
    return msgNodes == v.msgNodes() && raw == v.raw() ? v : new Parallel(msgNodes, raw);
  }

  private Merged merged(Merged v) {
    if (v == null) return v;
    var elements = map(v.elements(), item -> element(item, 0));
    var formatted = formatted(v.formatted());
    return elements == v.elements() && formatted == v.formatted()
        ? v
        : new Merged(elements, formatted, v.originalBody());
  }

  private Reference reference(Reference v) {
    if (v == null) return v;
    var elements = map(v.elements(), item -> element(item, 0));
    return elements == v.elements()
        ? v
        : new Reference(
            v.index(),
            v.messageId(),
            v.ignoreGetMessageError(),
            v.replyText(),
            elements,
            v.formattedBody());
  }

  private Metadata metadata(Metadata v) {
    if (v == null) return v;
    var raw = raw(v.raw());
    return raw == v.raw()
        ? v
        : new Metadata(
            v.groupId(),
            v.groupOpenid(),
            v.guildId(),
            v.channelId(),
            v.timestamp(),
            v.editedTimestamp(),
            v.mentionEveryone(),
            v.seq(),
            v.seqInChannel(),
            v.srcGuildId(),
            v.unionGroupOpenid(),
            raw);
  }

  private FormattedBody formatted(FormattedBody v) {
    if (v == null) return v;
    var entries = map(v.entries(), item -> entry(item, 0));
    return entries == v.entries()
        ? v
        : new FormattedBody(v.original(), v.title(), entries, v.complete());
  }

  private FormattedEntry entry(FormattedEntry v, int depth) {
    if (v == null || depth > 64) return v;
    var related = map(v.related(), item -> entry(item, depth + 1));
    var attachments = map(v.attachments(), this::formattedAttachment);
    return related == v.related() && attachments == v.attachments()
        ? v
        : new FormattedEntry(
            v.ordinal(),
            v.content(),
            v.senderName(),
            v.messageTypeLabel(),
            v.mergedRecord(),
            related,
            attachments,
            v.original(),
            v.complete());
  }

  // Match QqMessageParser.ATTACHMENT_FIELD and its first-value-wins semantics.
  private static final Pattern ATTACHMENT_FIELD =
      Pattern.compile("(?:^|(?<=\\h))(类型|文件名|尺寸|大小|URL)[:：]");

  private static String refreshUrlField(String raw, String original, String updated) {
    if (raw == null) return null;
    var fields = ATTACHMENT_FIELD.matcher(raw);
    while (fields.find()) {
      if (!fields.group(1).equals("URL")) continue;
      int start = fields.end();
      int end = fields.find() ? fields.start() : raw.length();
      while (start < end && Character.isWhitespace(raw.charAt(start))) start++;
      while (end > start && Character.isWhitespace(raw.charAt(end - 1))) end--;
      if (!raw.substring(start, end).equals(original)) return raw;
      return raw.substring(0, start) + updated + raw.substring(end);
    }
    return raw;
  }

  private FormattedAttachment formattedAttachment(FormattedAttachment v) {
    if (v == null) return v;
    var url = url(v.url());
    if (Objects.equals(url, v.url())) return v;
    var raw = refreshUrlField(v.raw(), v.url(), url);
    return new FormattedAttachment(
        v.ordinal(), v.typeLabel(), v.filename(), v.dimensions(), v.sizeText(), url, raw);
  }
}
