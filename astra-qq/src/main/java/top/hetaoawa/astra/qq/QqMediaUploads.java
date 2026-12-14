package top.hetaoawa.astra.qq;

import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import top.hetaoawa.astra.api.*;

final class QqMediaUploads {
  private static final int DIRECT_LIMIT = 5_000_000;
  private static final int PREFIX_LENGTH = 10_002_432;
  private static final Map<String, String> PART_HEADERS =
      Map.of("Content-Type", "application/octet-stream");
  private static final Pattern IMAGE_ETAG = Pattern.compile("(?:[Ww]/)?\"([0-9a-fA-F]{32})\"");

  private QqMediaUploads() {}

  static PlatformException expired() {
    return new PlatformException("Upload URL expired", 0, "MEDIA_UPLOAD_EXPIRED", "", true, null);
  }

  static CompletionStage<MediaImageResult> image(
      PlatformApi api, String filename, String contentType, byte[] input) {
    byte[] bytes = input.clone();
    var prepare =
        new MediaImagePayload.Prepare(
            filename, bytes.length, contentType, hash("MD5", bytes), hash("SHA-1", bytes));
    // Count from the beginning of the prepare request so that server and queue latency
    // cannot extend the validity granted by QQ.
    Instant requestedAt = Instant.now();
    return api.call("v2_media_images_prepare.post", Map.of(), Map.of(), prepare)
        .thenCompose(
            response -> {
              var data = response.data();
              String uploadId = required(data, "upload_id");
              Instant deadline =
                  requestedAt.plusSeconds(positive(data.get("expires_in"), "expires_in"));
              return api.uploadPart(url(data), bytes, Map.of("Content-Type", contentType), deadline)
                  .thenCompose(
                      uploaded -> {
                        String etag = QqJson.string(uploaded.data().get("etag")).strip();
                        if (etag.isEmpty())
                          etag =
                              uploaded.headers().entrySet().stream()
                                  .filter(h -> h.getKey().equalsIgnoreCase("ETag"))
                                  .flatMap(h -> h.getValue().stream())
                                  .findFirst()
                                  .orElse("")
                                  .strip();
                        var tag = IMAGE_ETAG.matcher(etag);
                        if (!tag.matches())
                          throw new PlatformException(
                              "Markdown image complete (upload_id="
                                  + uploadId
                                  + "): missing or invalid ETag",
                              0,
                              "MEDIA_ETAG_INVALID",
                              "",
                              true,
                              null);
                        return api.call(
                            "v2_media_images_complete.post",
                            Map.of(),
                            Map.of(),
                            new MediaImagePayload.Complete(uploadId, tag.group(1)));
                      });
            })
        .thenApply(
            response -> {
              var data = response.data();
              String uri = required(data, "url");
              if (!uri.startsWith("qqbot-media://image/v1/")
                  || uri.length() == "qqbot-media://image/v1/".length()) throw malformed("url");
              return new MediaImageResult(
                  required(data, "image_id"),
                  uri,
                  data.get("ttl") == null ? null : positive(data.get("ttl"), "ttl"));
            });
  }

  static CompletionStage<MediaUploadResult> url(
      PlatformApi api, ChatRef target, MediaUploadResult.Type type, URI url) {
    if (url.getHost() == null
        || url.getUserInfo() != null
        || !("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme())))
      throw new IllegalArgumentException("Invalid media URL");
    return files(api, target, type, "url", url.toString());
  }

  static CompletionStage<MediaUploadResult> bytes(
      QqPlatformWorkflows api,
      ChatRef target,
      MediaUploadResult.Type type,
      String filename,
      byte[] input) {
    if (input.length == 0) throw new IllegalArgumentException("Media bytes required");
    if (input.length <= DIRECT_LIMIT)
      return files(api, target, type, "file_data", Base64.getEncoder().encodeToString(input));
    if (filename == null || filename.isBlank())
      throw new IllegalArgumentException("Filename required for multipart media");
    byte[] bytes = input.clone();
    boolean group = target.scene() == Scene.GROUP;
    String prefix = group ? "v2_groups_group_id_" : "v2_users_user_id_";
    var path = Map.of(group ? "group_id" : "user_id", target.id());
    return stage(
            "upload_prepare",
            null,
            () ->
                api.call(
                    prefix + "upload_prepare.post",
                    path,
                    Map.of(),
                    Map.of(
                        "file_type", type.value(),
                        "file_size", Long.toString(bytes.length),
                        "file_name", filename,
                        "md5", hash("MD5", bytes),
                        "sha1", hash("SHA-1", bytes),
                        "md5_10m", hash("MD5", bytes, Math.min(bytes.length, PREFIX_LENGTH)))))
        .thenCompose(
            response -> {
              var data = response.data();
              String uploadId = QqJson.string(data.get("upload_id"));
              List<Part> parts;
              try {
                required(data, "upload_id");
                parts = parts(api, data, bytes.length);
              } catch (RuntimeException failure) {
                throw stageFailure("upload_prepare", uploadId, failure);
              }
              CompletionStage<ApiResponse> pending = CompletableFuture.completedFuture(response);
              for (Part part : parts) {
                pending =
                    pending.thenCompose(
                        ignored -> {
                          byte[] chunk =
                              Arrays.copyOfRange(
                                  bytes, part.offset(), part.offset() + part.length());
                          return stage(
                                  "upload_part",
                                  uploadId,
                                  () -> api.uploadPart(part.url(), chunk, PART_HEADERS))
                              .thenCompose(
                                  uploaded ->
                                      stage(
                                          "upload_part_finish",
                                          uploadId,
                                          () ->
                                              api.call(
                                                  prefix + "upload_part_finish.post",
                                                  path,
                                                  Map.of(),
                                                  Map.of(
                                                      "upload_id", uploadId,
                                                      "part_index", part.index(),
                                                      "block_size", Long.toString(part.length()),
                                                      "md5", hash("MD5", chunk)))));
                        });
              }
              return pending.thenCompose(
                  ignored ->
                      stage(
                          "files_merge",
                          uploadId,
                          () -> files(api, target, type, "upload_id", uploadId)));
            });
  }

  private static <T> CompletionStage<T> stage(
      String name, String uploadId, Supplier<CompletionStage<T>> request) {
    try {
      return request
          .get()
          .exceptionally(
              failure -> {
                throw stageFailure(name, uploadId, failure);
              });
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(stageFailure(name, uploadId, failure));
    }
  }

  private static PlatformException stageFailure(String stage, String uploadId, Throwable failure) {
    while (failure instanceof CompletionException && failure.getCause() != null)
      failure = failure.getCause();
    String context =
        stage + (uploadId == null || uploadId.isBlank() ? "" : " (upload_id=" + uploadId + ")");
    if (failure instanceof PlatformException platform)
      return new PlatformException(
          context + ": " + platform.getMessage(),
          platform.status(),
          platform.code(),
          platform.traceId(),
          platform.outcomeKnown(),
          platform,
          platform.headers());
    return new PlatformException(
        context + ": " + failure.getMessage(),
        0,
        "MEDIA_UPLOAD",
        "",
        !(failure instanceof CancellationException),
        failure);
  }

  private static CompletionStage<MediaUploadResult> files(
      PlatformApi api,
      ChatRef target,
      MediaUploadResult.Type type,
      String payloadKey,
      String value) {
    boolean group = target.scene() == Scene.GROUP;
    String operation =
        group ? "v2_groups_group_openid_files.post" : "v2_users_user_openid_files.post";
    return api.call(
            operation,
            Map.of(group ? "group_openid" : "user_openid", target.id()),
            Map.of(),
            Map.of("file_type", type.value(), "srv_send_msg", false, payloadKey, value))
        .thenApply(
            response ->
                new MediaUploadResult(
                    required(response.data(), "file_info"),
                    positive(response.data().get("ttl"), "ttl"),
                    target));
  }

  private record Part(int index, int offset, int length, String url) {}

  private record Descriptor(int index, Map<String, Object> fields) {}

  private static List<Part> parts(QqPlatformWorkflows api, Map<String, Object> data, int length) {
    long blockSize =
        data.containsKey("block_size") ? positive(data.get("block_size"), "block_size") : 0;
    var descriptors =
        QqJson.array(data.get("parts")).stream()
            .map(QqJson::object)
            .map(
                part -> {
                  long index =
                      QqJson.number(part.getOrDefault("part_index", part.get("index")), -1);
                  if (index < 0 || index > Integer.MAX_VALUE) throw malformed("part_index");
                  return new Descriptor((int) index, part);
                })
            .sorted(Comparator.comparingInt(Descriptor::index))
            .toList();
    if (descriptors.isEmpty() || descriptors.getFirst().index() > 1) throw malformed("parts");
    var parts = new ArrayList<Part>(descriptors.size());
    int expected = descriptors.getFirst().index();
    int offset = 0;
    for (Descriptor descriptor : descriptors) {
      if (descriptor.index() != expected++) throw malformed("part_index");
      long remaining = length - offset;
      long size =
          descriptor.fields().containsKey("block_size")
              ? positive(descriptor.fields().get("block_size"), "part block_size")
              : Math.min(blockSize, remaining);
      if (size <= 0 || size > remaining) throw malformed("part block_size");
      String uploadUrl = url(descriptor.fields());
      DirectQqApi.uploadUri(uploadUrl);
      api.checkUploadPartSize(uploadUrl, (int) size, PART_HEADERS);
      parts.add(new Part(descriptor.index(), offset, (int) size, uploadUrl));
      offset += (int) size;
    }
    if (offset != length) throw malformed("parts do not cover the file");
    return parts;
  }

  private static String url(Map<String, Object> data) {
    String url = QqJson.string(data.get("presigned_url"));
    return url.isBlank() ? required(data, "upload_url") : url;
  }

  private static String required(Map<String, Object> data, String key) {
    if (data.get(key) instanceof String string && !string.isBlank()) return string;
    throw malformed(key);
  }

  private static long positive(Object value, String key) {
    long number = QqJson.number(value, -1);
    if (number <= 0) throw malformed(key);
    return number;
  }

  private static PlatformException malformed(String key) {
    return new PlatformException(
        "Invalid QQ media response field: " + key, 0, "MEDIA_RESPONSE", "", true, null);
  }

  private static String hash(String algorithm, byte[] bytes) {
    return hash(algorithm, bytes, bytes.length);
  }

  private static String hash(String algorithm, byte[] bytes, int length) {
    try {
      var digest = MessageDigest.getInstance(algorithm);
      digest.update(bytes, 0, length);
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
