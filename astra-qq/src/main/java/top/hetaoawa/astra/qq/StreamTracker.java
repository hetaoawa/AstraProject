package top.hetaoawa.astra.qq;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import top.hetaoawa.astra.api.*;

/** One tracker per bot. Unknown, expired and completed streams cannot be resumed. */
final class StreamTracker {
  private record Key(String user, String id) {}

  private static String user(String path) {
    return URLDecoder.decode(path.split("/")[3].replace("+", "%2B"), StandardCharsets.UTF_8);
  }
  private record Progress(int index, int inputState) {}
  private final SequencedMap<Key, Progress> streams = new LinkedHashMap<>();
  private final Set<Key> busy = new HashSet<>();

  synchronized boolean continuation(String user, Map<String, Object> body) {
    if (!(body.get("stream_msg_id") instanceof String id) || id.isBlank()
        || !MessageChecks.integer(body.get("index"))) return false;
    var progress = streams.get(new Key(user, id));
    long index = ((Number) body.get("index")).longValue();
    return progress != null && index > progress.index() && index <= Integer.MAX_VALUE
        && (progress.inputState() != 11 || MessageChecks.integer(body.get("input_state"))
            && ((Number) body.get("input_state")).longValue() == 20);
  }

  synchronized void begin(String path, C2cStreamChunk chunk) {
    if (chunk == null || chunk.index() == 0) return;
    var key = new Key(user(path), chunk.streamMsgId());
    var previous = streams.get(key);
    if (previous == null || chunk.index() <= previous.index()
        || previous.inputState() == 11 && chunk.inputState() != 20 || !busy.add(key))
      throw new IllegalArgumentException("Invalid stream continuation");
  }

  synchronized void finish(String path, C2cStreamChunk chunk, ApiResponse response) {
    if (chunk == null) return;
    var key = new Key(user(path), chunk.streamMsgId());
    busy.remove(key);
    if (response == null) return;
    streams.remove(key);
    if (chunk.inputState() == 10 || chunk.inputState() == 20) return;
    if (response.data().get("id") instanceof String id && !id.isBlank()) {
      streams.putLast(new Key(user(path), id), new Progress(chunk.index(), chunk.inputState()));
      if (streams.size() > 8192) {
        var iterator = streams.keySet().iterator();
        while (iterator.hasNext()) {
          if (busy.contains(iterator.next())) continue;
          iterator.remove();
          break;
        }
      }
    }
  }
}
