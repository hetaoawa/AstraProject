package top.hetaoawa.astra.core;

import java.util.List;
import top.hetaoawa.astra.api.ChatRef;
import top.hetaoawa.astra.api.Event;
import top.hetaoawa.astra.api.Message;

public interface EventCodec {
  String encode(Event event);

  Event decode(String json);

  /** Historical processing keys for deduplicating events across codec changes. */
  default List<String> alternateKeys(Event event) {
    return List.of();
  }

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
