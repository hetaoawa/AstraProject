package top.hetaoawa.astra.api;

import java.util.Map;
import java.util.concurrent.CompletionStage;

public interface Messaging {
  /**
   * C2C and full-mode group sends prefer the newest usable message ID in the conversation. If it
   * becomes unusable, the send selects another ID or falls back to proactive delivery.
   */
  CompletionStage<ApiResponse> send(ChatRef chat, Map<String, Object> body);

  /**
   * Always replies to this source; an expired or exhausted source fails without choosing another.
   */
  CompletionStage<ApiResponse> reply(MessageEvent source, Map<String, Object> body);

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
