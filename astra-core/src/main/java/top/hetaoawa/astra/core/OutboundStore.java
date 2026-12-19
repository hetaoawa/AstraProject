package top.hetaoawa.astra.core;

import java.util.Set;

public interface OutboundStore {
  record Reply(String messageId, int sequence, long expiresAt) {}

  record GroupReply(String chatKey, String adminOpenid, boolean automatic) {}

  record GroupSender(String userOpenid, String unionOpenid) {}

  /** Repeated observations must not replenish a message's remaining replies or extend its life. */
  void rememberReply(String chatKey, String messageId, long expiresAt, int maximum);

  /** Atomically reserves a reply. A null messageId selects the newest usable ID. */
  default Reply claimReply(String chatKey, String messageId, long now) {
    return claimReply(chatKey, messageId, now, null);
  }

  default Reply claimReply(String chatKey, String messageId, long now, Integer expectedSequence) {
    return claimReply(chatKey, messageId, now, expectedSequence, Set.of());
  }

  Reply claimReply(
      String chatKey, String messageId, long now, Integer expectedSequence, Set<String> excluded);

  void observeGroupReply(
      String chatKey,
      String messageId,
      long occurredAt,
      long expiresAt,
      boolean fullMode,
      String adminOpenid,
      Boolean adminHasRole,
      GroupSender sender);

  GroupSender groupSender(String chatKey, String messageId, long now);

  default Reply claimGroupReply(
      GroupReply group, String messageId, long now, Integer expectedSequence) {
    return claimGroupReply(group, messageId, now, expectedSequence, Set.of());
  }

  Reply claimGroupReply(
      GroupReply group, String messageId, long now, Integer expectedSequence, Set<String> excluded);

  default void checkReply(String chatKey, String messageId, long now) {}

  void checkGroupReply(GroupReply group, Reply reply, long now);

  /**
   * Returns -1 for a job no longer pending, or the privilege generation used (0 for base quota).
   */
  long startGroupReply(String jobId, GroupReply group, Reply reply, long now);

  /** Revalidate the next candidate under the original consumer's STARTED ownership. */
  long continueStarted(String jobId, GroupReply group, Reply reply, long now);

  /** Record a definitive refusal without releasing ownership of the job. */
  boolean retryRejectedReply(
      String jobId,
      String chatKey,
      String messageId,
      GroupReply group,
      long generation,
      boolean quotaRejected,
      long now,
      long expiresAt);

  void finishGroupReply(
      String jobId,
      String state,
      String result,
      GroupReply group,
      long generation,
      boolean quotaRejected,
      long now,
      long expiresAt);

  void reserve(String id, String bot, String owner);

  boolean start(String id);

  void finish(String id, String state, String result);

  /** A redelivered terminal job needs only a transport acknowledgement. */
  default boolean settled(String id) {
    return false;
  }

  /** Only the owner of the transition to a terminal state may notify observers. */
  default boolean tryFinish(String id, String state, String result) {
    finish(id, state, result);
    return true;
  }

  default boolean tryFinishGroupReply(
      String id, String state, String result, GroupReply group, long generation,
      boolean quotaRejected, long now, long expiresAt) {
    finishGroupReply(id, state, result, group, generation, quotaRejected, now, expiresAt);
    return true;
  }

  /** Verify a possibly committed completion after the storage client reported a failure. */
  default boolean finished(String id, String state, String result) {
    return false;
  }

  void cancel(String bot, String owner);

  void recover(boolean durable);

  int nextReply(String key, int maximum);
}
