package top.hetaoawa.astra.api;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface Messaging {
  /** Local validity window for QQ notice replies, measured from the event timestamp. */
  Duration DEFAULT_NOTICE_REPLY_TTL = Duration.ofSeconds(30);

  /**
   * C2C and full-mode group sends prefer the newest usable message ID in the conversation. If it
   * becomes unusable, the send selects another ID or falls back to proactive delivery.
   */
  CompletionStage<ApiResponse> send(ChatRef chat, Map<String, Object> body);

  /**
   * Always replies to this source; an expired or exhausted source fails without choosing another.
   */
  CompletionStage<ApiResponse> reply(MessageEvent source, Map<String, Object> body);

  default CompletionStage<ApiResponse> reply(NoticeEvent source, Map<String, Object> body) {
    return reply(source, body, DEFAULT_NOTICE_REPLY_TTL);
  }

  /** Replies using the source notice's outer event ID within the specified local validity window. */
  default CompletionStage<ApiResponse> reply(
      NoticeEvent source, Map<String, Object> body, Duration validity) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException("Passive notice reply unavailable"));
  }

  default CompletionStage<ApiResponse> reply(NoticeEvent source, MessagePayload body) {
    return reply(source, body.toMap());
  }

  default CompletionStage<ApiResponse> reply(
      NoticeEvent source, MessagePayload body, Duration validity) {
    return reply(source, body.toMap(), validity);
  }

  default CompletionStage<ApiResponse> replyText(NoticeEvent source, String text) {
    return reply(source, Map.of("content", text, "msg_type", 0));
  }

  /** Replies privately to the verified sender of a group message, spending that message's quota. */
  default CompletionStage<ApiResponse> replyPrivately(
      MessageEvent source, String userOpenid, Map<String, Object> body) {
    return java.util.concurrent.CompletableFuture.failedFuture(
        new UnsupportedOperationException("Private group reply unavailable"));
  }

  default CompletionStage<ApiResponse> replyPrivately(
      MessageEvent source, String userOpenid, MessagePayload body) {
    return replyPrivately(source, userOpenid, body.toMap());
  }

  CompletionStage<ApiResponse> recall(ChatRef chat, String messageId);

  default CompletionStage<ApiResponse> send(ChatRef chat, MessagePayload body) {
    return send(chat, body.toMap());
  }

  default CompletionStage<ApiResponse> reply(MessageEvent source, MessagePayload body) {
    return reply(source, body.toMap());
  }

  default CompletionStage<ApiResponse> replyText(MessageEvent event, String text) {
    return reply(event, Map.of("content", text, "msg_type", 0));
  }
}
