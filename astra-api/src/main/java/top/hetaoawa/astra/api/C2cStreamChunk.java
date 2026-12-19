package top.hetaoawa.astra.api;

import java.util.*;
import top.hetaoawa.astra.api.MessagePayload.SuggestPrompt;

public record C2cStreamChunk(
    String inputMode, Integer inputState, int index, String contentType, String contentRaw,
    String eventId, String msgId, String streamMsgId, Integer msgSeq, Boolean isWakeup,
    List<SuggestPrompt> suggestPrompt) implements RequestPayload {
  public static final String INPUT_MODE_APPEND = "append", INPUT_MODE_REPLACE = "replace";
  public static final int INPUT_STATE_GENERATING = 1, INPUT_STATE_CONTENT_DONE = 10,
      INPUT_STATE_SUGGEST_GENERATING = 11, INPUT_STATE_COMPLETED = 20;
  public static final String CONTENT_TYPE_TEXT = "text", CONTENT_TYPE_MARKDOWN = "markdown";

  public C2cStreamChunk {
    suggestPrompt = MessagePayload.suggestions(suggestPrompt);
    if (inputMode != null && !Set.of("append", "replace").contains(inputMode)
        || inputState != null && !Set.of(1, 10, 11, 20).contains(inputState)
        || contentType != null && !Set.of("text", "markdown").contains(contentType)
        || msgId != null && !msgId.isBlank() && eventId != null && !eventId.isBlank()
        || suggestPrompt != null && !Integer.valueOf(20).equals(inputState)
        || index < 0 || (index == 0) != (streamMsgId == null)
        || streamMsgId != null && streamMsgId.isBlank())
      throw new IllegalArgumentException("Invalid C2C stream chunk");
  }

  public static C2cStreamChunk first(String text) {
    return new C2cStreamChunk("append", 1, 0, "text", text, null, null, null, null, null, null);
  }

  public C2cStreamChunk next(ApiResponse previous, int state, String text, List<SuggestPrompt> items) {
    if (!(previous.data().get("id") instanceof String id))
      throw new IllegalArgumentException("Missing stream response id");
    return new C2cStreamChunk(inputMode, state, Math.incrementExact(index), contentType, text,
        eventId, msgId, id, msgSeq, isWakeup, items);
  }
}
