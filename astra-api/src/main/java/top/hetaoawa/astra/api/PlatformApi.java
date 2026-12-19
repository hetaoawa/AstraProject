package top.hetaoawa.astra.api;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface PlatformApi {
  default CompletionStage<ApiResponse> streamMessage(String userOpenid, C2cStreamChunk chunk) {
    return call("v2_users_user_openid_stream_messages.post", Map.of("user_openid", userOpenid),
        Map.of(), chunk);
  }

  /** Queries the user's C2C profile; the platform requires an existing friend relationship. */
  default CompletionStage<UserInfo> userInfo(String userOpenid) {
    if (userOpenid == null || userOpenid.isBlank())
      throw new IllegalArgumentException("Nonempty user_openid required");
    return call(
            "v2_users_user_openid_info.get", Map.of("user_openid", userOpenid), Map.of(), Map.of())
        .thenApply(UserInfo::from);
  }

  default Moderation moderation() {
    return new Moderation(this);
  }

  default CompletionStage<ApiResponse> call(
      String operation, Map<String, String> path, Map<String, Object> query, RequestPayload body) {
    return call(operation, path, query, body.toMap());
  }

  java.util.concurrent.CompletionStage<ApiResponse> multipart(
      String method,
      String relativePath,
      java.util.Map<String, String> fields,
      java.util.Map<String, UploadFile> files);

  Map<String, ApiOperation> operations();

  CompletionStage<ApiResponse> call(
      String operation,
      Map<String, String> path,
      Map<String, Object> query,
      Map<String, Object> body);

  CompletionStage<ApiResponse> raw(
      String method, String relativePath, Map<String, Object> query, Map<String, Object> body);

  CompletionStage<ApiResponse> uploadPart(
      String uploadUrl, byte[] bytes, Map<String, String> headers);

  /** Uploads a binary part with an absolute deadline, including time spent waiting in a queue. */
  default CompletionStage<ApiResponse> uploadPart(
      String url, byte[] bytes, Map<String, String> headers, java.time.Instant deadline) {
    if (!java.time.Instant.now().isBefore(deadline))
      return CompletableFuture.failedFuture(new IllegalStateException("Upload URL expired"));
    return uploadPart(url, bytes, headers);
  }

  /** Acknowledges the interaction using the plugin's response code. */
  default CompletionStage<InteractionAckResult> ackInteraction(
      NoticeEvent event, InteractionAckResult.Code code) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Interaction ACK unavailable"));
  }

  /**
   * Returns the latest raw rkey query value for private chats ({@code appid=1406}),
   * independent of whether History is enabled. Returns null if unavailable or one hour old or older.
   */
  default String latestPrivateRkey() {
    return null;
  }

  /**
   * Returns the latest raw rkey query value for group chats ({@code appid=1407}),
   * independent of whether History is enabled. Returns null if unavailable or one hour old or older.
   */
  default String latestGroupRkey() {
    return null;
  }

  /** Downloads a QQ attachment anonymously, preferring the WAV variant when available. */
  default CompletionStage<InboundMediaResult> downloadInbound(
      InboundAttachment attachment, int maxBytes) {
    return downloadInbound(attachment, true, maxBytes, Duration.ofSeconds(15));
  }

  default CompletionStage<InboundMediaResult> downloadInbound(
      InboundAttachment attachment, boolean preferWav, int maxBytes, Duration timeout) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Inbound media unavailable"));
  }

  /** Uploads bytes as a reusable Markdown image. */
  default CompletionStage<MediaImageResult> uploadMarkdownImage(
      String filename, String contentType, byte[] bytes) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Markdown upload unavailable"));
  }

  /** Uploads media for later use with {@link MessagePayload.Media} in the given chat. */
  default CompletionStage<MediaUploadResult> uploadMedia(
      ChatRef target, MediaUploadResult.Type type, String filename, byte[] bytes) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Media upload unavailable"));
  }

  default CompletionStage<MediaUploadResult> uploadMedia(
      ChatRef target, MediaUploadResult.Type type, java.net.URI url) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Media upload unavailable"));
  }

  default CompletionStage<MediaUploadResult> uploadVoice(
      ChatRef target, String filename, byte[] bytes) {
    return uploadMedia(target, MediaUploadResult.Type.VOICE, filename, bytes);
  }

  default CompletionStage<MediaUploadResult> uploadVoice(ChatRef target, java.net.URI url) {
    return uploadMedia(target, MediaUploadResult.Type.VOICE, url);
  }
}
