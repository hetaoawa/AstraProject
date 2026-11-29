package top.hetaoawa.astra.storage;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

public final class JsonSupport {
  private static final String ZLIB_PREFIX = "ZLIB:";
  private static final int COMPRESS_THRESHOLD_BYTES = 256;

  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new JavaTimeModule())
          .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL)
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

  private JsonSupport() {}

  public static String write(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalArgumentException("JSON encoding failed", e);
    }
  }

  public static <T> T read(String json, Class<T> type) {
    try {
      return MAPPER.readValue(json, type);
    } catch (Exception e) {
      throw new IllegalArgumentException("JSON decoding failed", e);
    }
  }

  @SuppressWarnings("unchecked")
  public static java.util.Map<String, Object> map(String json) {
    return read(json, java.util.Map.class);
  }

  public static String compressIfBeneficial(String text) {
    if (text == null) return null;
    byte[] input = text.getBytes(StandardCharsets.UTF_8);
    if (input.length < COMPRESS_THRESHOLD_BYTES) return text;
    Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    try {
      deflater.setInput(input);
      deflater.finish();
      ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, input.length / 2));
      byte[] buffer = new byte[1024];
      while (!deflater.finished()) {
        int count = deflater.deflate(buffer);
        if (count == 0 && deflater.needsInput()) break;
        out.write(buffer, 0, count);
      }
      String encoded = ZLIB_PREFIX + Base64.getEncoder().encodeToString(out.toByteArray());
      return encoded.length() < text.length() ? encoded : text;
    } finally {
      deflater.end();
    }
  }

  public static String decompressIfNeeded(String stored) {
    if (stored == null || !stored.startsWith(ZLIB_PREFIX)) return stored;
    byte[] compressed = Base64.getDecoder().decode(stored.substring(ZLIB_PREFIX.length()));
    Inflater inflater = new Inflater();
    try {
      inflater.setInput(compressed);
      ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(128, compressed.length * 2));
      byte[] buffer = new byte[1024];
      while (!inflater.finished()) {
        int count = inflater.inflate(buffer);
        if (count == 0) {
          if (inflater.needsInput() || inflater.needsDictionary()) break;
        } else out.write(buffer, 0, count);
      }
      return out.toString(StandardCharsets.UTF_8);
    } catch (DataFormatException e) {
      throw new IllegalArgumentException("Stored compressed JSON decoding failed", e);
    } finally {
      inflater.end();
    }
  }
}
