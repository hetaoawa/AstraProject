package top.hetaoawa.astra.core;

import top.hetaoawa.astra.api.ChatRef;
import top.hetaoawa.astra.api.Event;
import top.hetaoawa.astra.api.Message;

public interface EventCodec {
  String encode(Event event);

  Event decode(String json);

  /**
   * Optional compact message encoding for storage layers. Returning {@code null} falls back to
   * standard JSON serialization.
   */
  default String encodeMessage(ChatRef chat, String eventKey, Message message, boolean outgoing) {
    return null;
  }

  /**
   * Optional message decoding paired with {@link #encodeMessage}. Returning {@code null} falls back
   * to standard JSON deserialization.
   */
  default Message decodeMessage(ChatRef chat, String eventKey, String json) {
    return null;
  }
}
