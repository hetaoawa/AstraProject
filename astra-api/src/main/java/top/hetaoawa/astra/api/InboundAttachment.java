package top.hetaoawa.astra.api;

import java.math.BigDecimal;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Read-only view of a QQ attachment, including older payloads with protocol-relative URLs. */
public record InboundAttachment(
    Kind kind,
    String contentType,
    String filename,
    Long size,
    Integer width,
    Integer height,
    URI url,
    URI voiceWavUrl) {
  public enum Kind {
    VOICE,
    FILE,
    IMAGE,
    VIDEO,
    AUDIO,
    UNKNOWN
  }

  public enum Variant {
    ORIGINAL,
    VOICE_WAV
  }

  public static InboundAttachment from(Message.Segment segment) {
    return from(segment.data());
  }

  public static InboundAttachment from(MessageContent.Attachment attachment) {
    var fields = new LinkedHashMap<String, Object>();
    if (attachment.raw() != null) fields.putAll(attachment.raw());
    fields.putIfAbsent("url", attachment.url());
    fields.putIfAbsent("voice_wav_url", attachment.voiceWavUrl());
    fields.putIfAbsent("filename", attachment.filename());
    fields.putIfAbsent("content_type", attachment.contentType());
    fields.putIfAbsent("size", attachment.size());
    fields.putIfAbsent("width", attachment.width());
    fields.putIfAbsent("height", attachment.height());
    return from(fields);
  }

  public static InboundAttachment from(Map<String, ?> raw) {
    String mime = string(raw.get("content_type"));
    String filename = string(raw.get("filename"));
    if (filename == null) filename = string(raw.get("file_name"));
    String type = string(raw.get("type"));
    URI wav = httpUri(raw.get("voice_wav_url"));
    String category = mime == null ? type : mime.split("[/;]", 2)[0];
    Kind kind;
    if (wav != null || "voice".equalsIgnoreCase(type)) kind = Kind.VOICE;
    else if ("file".equalsIgnoreCase(type)) kind = Kind.FILE;
    else {
      kind =
          switch (category == null ? "" : category.strip().toLowerCase(Locale.ROOT)) {
            case "voice" -> Kind.VOICE;
            case "image" -> Kind.IMAGE;
            case "video" -> Kind.VIDEO;
            case "audio" -> Kind.AUDIO;
            case "file", "application" -> Kind.FILE;
            default -> Kind.UNKNOWN;
          };
    }
    return new InboundAttachment(
        kind,
        mime,
        filename,
        number(raw.get("size"), Long.MAX_VALUE),
        dimension(raw.get("width")),
        dimension(raw.get("height")),
        httpUri(raw.get("url")),
        wav);
  }

  public Variant preferredVariant(boolean preferWav) {
    return voiceWavUrl != null && (preferWav || url == null) ? Variant.VOICE_WAV : Variant.ORIGINAL;
  }

  private static URI httpUri(Object value) {
    String text = string(value);
    if (text == null) return null;
    try {
      URI uri = URI.create(text.startsWith("//") ? "https:" + text : text);
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
              && uri.getHost() != null
              && uri.getUserInfo() == null
          ? uri
          : null;
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  private static String string(Object value) {
    return value instanceof String s && !s.isBlank() ? s : null;
  }

  private static Integer dimension(Object value) {
    Long number = number(value, Integer.MAX_VALUE);
    return number == null || number == 0 ? null : number.intValue();
  }

  private static Long number(Object value, long max) {
    if (!(value instanceof Number) && !(value instanceof String)) return null;
    try {
      long size = new BigDecimal(value.toString()).longValueExact();
      return size >= 0 && size <= max ? size : null;
    } catch (NumberFormatException | ArithmeticException ignored) {
      return null;
    }
  }

  @Override
  public String toString() {
    return "InboundAttachment[kind="
        + kind
        + ", contentType="
        + contentType
        + ", size="
        + size
        + ", width="
        + width
        + ", height="
        + height
        + "]";
  }
}
