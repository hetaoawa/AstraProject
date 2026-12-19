package top.hetaoawa.astra.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import top.hetaoawa.astra.api.Keys;
import top.hetaoawa.astra.api.PlatformException;
import top.hetaoawa.astra.core.*;

public final class JdbcOutboundStore implements OutboundStore {
  private static final GroupPolicy UNKNOWN = new GroupPolicy(-1, false, "", -1, false, 0, 0);
  private static final int BASE_GROUP_QUOTA = 5;
  private static final int ELEVATED_GROUP_QUOTA = 50;
  private static final int REJECTIONS_BEFORE_DOWNGRADE = 3;

  private record GroupPolicy(
      long modeAt,
      boolean fullMode,
      String adminKey,
      long roleAt,
      boolean elevated,
      long generation,
      int rejectionStreak) {
    long privilege(String adminOpenid) {
      return elevated
              && adminOpenid != null
              && !adminOpenid.isBlank()
              && adminKey.equals(Keys.join(adminOpenid))
          ? generation
          : 0;
    }
  }

  private record Context(String key, String messageId, int sequence, long expiresAt) {}

  private final JdbcDatabase db;
  private final java.util.function.BooleanSupplier available;

  public JdbcOutboundStore(JdbcDatabase db) {
    this(db, () -> true);
  }

  public JdbcOutboundStore(JdbcDatabase db, java.util.function.BooleanSupplier available) {
    this.db = db;
    this.available = available;
  }

  private void requireLease() {
    if (!available.getAsBoolean())
      throw new IllegalStateException("Runtime lease unavailable; request not started");
  }

  public synchronized void rememberReply(
      String chatKey, String messageId, long expiresAt, int maximum) {
    if (messageId == null || messageId.isBlank() || maximum < 1)
      throw new IllegalArgumentException("Message ID and positive reply limit required");
    if (expiresAt <= System.currentTimeMillis()) return;
    String key = top.hetaoawa.astra.api.Keys.join(chatKey, messageId);
    db.transaction.executeWithoutResult(
        tx -> {
          var existing =
              db.jdbc.query(
                  "SELECT expires_at FROM astra_reply_contexts WHERE reply_key=?",
                  (r, n) -> r.getLong(1),
                  key);
          if (existing.isEmpty())
            db.jdbc.update(
                "INSERT INTO"
                    + " astra_reply_contexts(reply_key,chat_key,message_id,next_seq,maximum,expires_at)"
                    + " VALUES(?,?,?,0,?,?)",
                key,
                chatKey,
                messageId,
                maximum,
                expiresAt);
          else if (existing.getFirst() > expiresAt)
            db.jdbc.update(
                "UPDATE astra_reply_contexts SET expires_at=? WHERE reply_key=?", expiresAt, key);
        });
  }

  public synchronized Reply claimReply(
      String chatKey, String messageId, long now, Integer expectedSequence, Set<String> excluded) {
    return claim(chatKey, messageId, now, null, expectedSequence, excluded);
  }

  public synchronized Reply claimGroupReply(
      GroupReply group,
      String messageId,
      long now,
      Integer expectedSequence,
      Set<String> excluded) {
    return claim(group.chatKey(), messageId, now, group, expectedSequence, excluded);
  }

  private Reply claim(
      String chatKey,
      String messageId,
      long now,
      GroupReply group,
      Integer expectedSequence,
      Set<String> excluded) {
    requireLease();
    return db.transaction.execute(
        tx -> {
          int maximum = 0;
          if (group != null) {
            var policy = groupPolicy(chatKey);
            if (group.automatic() && !policy.fullMode()) return null;
            maximum = groupQuota(policy, group);
          }
          String limit = group == null ? "maximum" : Integer.toString(maximum);
          List<Object> parameters = new ArrayList<>();
          parameters.add(chatKey);
          parameters.add(now);
          String filter = "";
          if (messageId != null) {
            filter = " AND reply_key=?";
            parameters.add(Keys.join(chatKey, messageId));
          } else if (!excluded.isEmpty()) {
            filter =
                " AND reply_key NOT IN ("
                    + String.join(",", Collections.nCopies(excluded.size(), "?"))
                    + ")";
            for (String id : excluded) parameters.add(Keys.join(chatKey, id));
          }
          var candidates =
              db.jdbc.query(
                  "SELECT reply_key,message_id,next_seq,expires_at FROM astra_reply_contexts"
                      + " WHERE chat_key=? AND rejected=0 AND expires_at>? AND next_seq<"
                      + limit
                      + filter
                      + " ORDER BY expires_at DESC,reply_key DESC LIMIT 1",
                  (r, n) -> new Context(r.getString(1), r.getString(2), r.getInt(3), r.getLong(4)),
                  parameters.toArray());
          for (var row : candidates) {
            int sequence = row.sequence() + 1;
            if (expectedSequence != null && sequence != expectedSequence)
              throw new PlatformException(
                  "msg_seq does not match the next unused reply sequence",
                  0,
                  "REPLY_SEQUENCE_MISMATCH",
                  "",
                  true,
                  null);
            if (db.jdbc.update(
                    "UPDATE astra_reply_contexts SET next_seq=? WHERE reply_key=? AND next_seq=?"
                        + " AND rejected=0 AND expires_at>? AND next_seq<"
                        + limit,
                    sequence,
                    row.key(),
                    row.sequence(),
                    now)
                == 1) return new Reply(row.messageId(), sequence, row.expiresAt());
          }
          return null;
        });
  }

  public synchronized void observeGroupReply(
      String chatKey,
      String messageId,
      long occurredAt,
      long expiresAt,
      boolean fullMode,
      String adminOpenid,
      Boolean adminHasRole,
      GroupSender sender) {
    requireLease();
    db.transaction.executeWithoutResult(
        tx -> {
          rememberReply(chatKey, messageId, expiresAt, BASE_GROUP_QUOTA);
          if (sender != null)
            db.jdbc.update(
                "UPDATE astra_reply_contexts SET sender_user_openid=COALESCE(sender_user_openid,?),"
                    + "sender_union_openid=COALESCE(sender_union_openid,?) WHERE reply_key=? AND rejected=0",
                sender.userOpenid(),
                sender.unionOpenid(),
                Keys.join(chatKey, messageId));
          var old = groupPolicy(chatKey);
          var next = old;
          // When timestamps tie, prefer the observation that grants fewer capabilities.
          if (occurredAt > old.modeAt()
              || occurredAt == old.modeAt() && !fullMode && old.fullMode())
            next =
                new GroupPolicy(
                    occurredAt,
                    fullMode,
                    old.adminKey(),
                    old.roleAt(),
                    old.elevated(),
                    old.generation(),
                    old.rejectionStreak());
          if (adminHasRole != null && adminOpenid != null && !adminOpenid.isBlank()) {
            String adminKey = Keys.join(adminOpenid);
            boolean sameAdmin = old.adminKey().equals(adminKey);
            if (!sameAdmin
                || occurredAt > old.roleAt()
                || occurredAt == old.roleAt() && !adminHasRole && old.elevated()) {
              boolean samePrivilege = sameAdmin && old.elevated() == adminHasRole;
              next =
                  new GroupPolicy(
                      next.modeAt(),
                      next.fullMode(),
                      adminKey,
                      occurredAt,
                      adminHasRole,
                      samePrivilege ? old.generation() : old.generation() + 1,
                      samePrivilege ? old.rejectionStreak() : 0);
            }
          }
          if (!next.equals(old)) saveGroupPolicy(chatKey, old == UNKNOWN, next);
        });
  }

  public synchronized GroupSender groupSender(String chatKey, String messageId, long now) {
    return db
        .jdbc
        .query(
            "SELECT sender_user_openid,sender_union_openid FROM astra_reply_contexts"
                + " WHERE reply_key=? AND rejected=0 AND expires_at>?",
            (r, n) -> new GroupSender(r.getString(1), r.getString(2)),
            Keys.join(chatKey, messageId),
            now)
        .stream()
        .findFirst()
        .orElse(null);
  }

  public synchronized long startGroupReply(String jobId, GroupReply group, Reply reply, long now) {
    requireLease();
    return db.transaction.execute(
        tx -> {
          var policy = validateGroupReply(group, reply, now);
          return start(jobId) ? policy.privilege(group.adminOpenid()) : -1L;
        });
  }

  public synchronized void checkGroupReply(GroupReply group, Reply reply, long now) {
    requireLease();
    validateGroupReply(group, reply, now);
  }

  private GroupPolicy validateGroupReply(GroupReply group, Reply reply, long now) {
    var policy = groupPolicy(group.chatKey());
    if (group.automatic() && !policy.fullMode() || reply.sequence() > groupQuota(policy, group))
      throw new PlatformException(
          "Group reply is no longer allowed by the current mode or quota",
          0,
          "REPLY_UNAVAILABLE",
          "",
          true,
          null);
    checkReply(group.chatKey(), reply.messageId(), now);
    if (reply.expiresAt() <= now)
      throw new PlatformException(
          "Passive reply expired before transmission", 0, "REPLY_EXPIRED", "", true, null);
    return policy;
  }

  @Override
  public void checkReply(String chatKey, String messageId, long now) {
    var contexts =
        db.jdbc.query(
            "SELECT expires_at FROM astra_reply_contexts WHERE reply_key=? AND rejected=0",
            (r, n) -> r.getLong(1),
            Keys.join(chatKey, messageId));
    if (contexts.isEmpty() || contexts.getFirst() <= now)
      throw new PlatformException(
          "Passive reply expired before transmission", 0, "REPLY_EXPIRED", "", true, null);
  }

  private boolean isStarted(String jobId) {
    return db.jdbc.query("SELECT state FROM astra_outbound WHERE job_id=?",
        rows -> rows.next() && "STARTED".equals(rows.getString(1)), jobId);
  }

  public synchronized long continueStarted(String jobId, GroupReply group, Reply reply, long now) {
    requireLease();
    return db.transaction.execute(tx -> {
      if (!isStarted(jobId)) return -1L;
      return group == null ? 0L : validateGroupReply(group, reply, now).privilege(group.adminOpenid());
    });
  }

  public synchronized boolean retryRejectedReply(
      String jobId,
      String chatKey,
      String messageId,
      GroupReply group,
      long generation,
      boolean quotaRejected,
      long now,
      long expiresAt) {
    requireLease();
    return db.transaction.execute(
        tx -> {
          if (!isStarted(jobId)) return false;
          // Relationship cleanup may already have deleted the reservation while HTTP was in flight.
          String conflict = db.dialect.equals("mysql")
              ? " ON DUPLICATE KEY UPDATE " : " ON CONFLICT(reply_key) DO UPDATE SET ";
          db.jdbc.update(
              "INSERT INTO astra_reply_contexts"
                  + "(reply_key,chat_key,message_id,next_seq,maximum,expires_at,rejected)"
                  + " VALUES(?,?,?,0,0,?,1)" + conflict
                  + "rejected=1,sender_user_openid=NULL,sender_union_openid=NULL",
              Keys.join(chatKey, messageId), chatKey, messageId, expiresAt);
          if (group != null)
            recordGroupReplyOutcome(group, generation, quotaRejected, now, expiresAt);
          return true;
        });
  }

  public synchronized void finishGroupReply(
      String jobId,
      String state,
      String result,
      GroupReply group,
      long generation,
      boolean quotaRejected,
      long now,
      long expiresAt) {
    tryFinishGroupReply(jobId, state, result, group, generation, quotaRejected, now, expiresAt);
  }

  @Override
  public synchronized boolean tryFinishGroupReply(
      String jobId, String state, String result, GroupReply group, long generation,
      boolean quotaRejected, long now, long expiresAt) {
    return Boolean.TRUE.equals(db.transaction.execute(tx -> {
      if (finishJob(jobId, state, result) == 0) return false;
      recordGroupReplyOutcome(group, generation, quotaRejected, now, expiresAt);
      return true;
    }));
  }

  private void recordGroupReplyOutcome(
      GroupReply group, long generation, boolean quotaRejected, long now, long expiresAt) {
    if (generation == 0) return;
    var policy = groupPolicy(group.chatKey());
    if (policy.privilege(group.adminOpenid()) != generation) return;
    if (quotaRejected && now >= expiresAt) return;
    int streak = quotaRejected ? policy.rejectionStreak() + 1 : 0;
    boolean elevated = streak < REJECTIONS_BEFORE_DOWNGRADE;
    saveGroupPolicy(
        group.chatKey(),
        false,
        new GroupPolicy(
            policy.modeAt(),
            policy.fullMode(),
            policy.adminKey(),
            elevated ? policy.roleAt() : Math.max(now, policy.roleAt()),
            elevated,
            policy.generation(),
            elevated ? streak : 0));
  }

  private static int groupQuota(GroupPolicy policy, GroupReply group) {
    return policy.privilege(group.adminOpenid()) == 0 ? BASE_GROUP_QUOTA : ELEVATED_GROUP_QUOTA;
  }

  private GroupPolicy groupPolicy(String chatKey) {
    return db
        .jdbc
        .query(
            "SELECT mode_at,full_mode,admin_key,role_at,elevated,generation,rejection_streak"
                + " FROM astra_group_reply_policy WHERE chat_key=?",
            (r, n) ->
                new GroupPolicy(
                    r.getLong(1),
                    r.getInt(2) != 0,
                    r.getString(3),
                    r.getLong(4),
                    r.getInt(5) != 0,
                    r.getLong(6),
                    r.getInt(7)),
            chatKey)
        .stream()
        .findFirst()
        .orElse(UNKNOWN);
  }

  private void saveGroupPolicy(String chatKey, boolean insert, GroupPolicy policy) {
    String sql =
        insert
            ? "INSERT INTO astra_group_reply_policy"
                  + " (mode_at,full_mode,admin_key,role_at,elevated,generation,rejection_streak,chat_key)"
                  + " VALUES(?,?,?,?,?,?,?,?)"
            : "UPDATE astra_group_reply_policy SET mode_at=?,full_mode=?,admin_key=?,role_at=?,"
                + "elevated=?,generation=?,rejection_streak=? WHERE chat_key=?";
    db.jdbc.update(
        sql,
        policy.modeAt(),
        policy.fullMode() ? 1 : 0,
        policy.adminKey(),
        policy.roleAt(),
        policy.elevated() ? 1 : 0,
        policy.generation(),
        policy.rejectionStreak(),
        chatKey);
  }

  public void reserve(String id, String bot, String owner) {
    db.jdbc.update(
        "INSERT INTO astra_outbound(job_id,bot_key,plugin_id,state,result_json,created_at)"
            + " VALUES(?,?,?,'PENDING','',?)",
        id,
        bot,
        owner,
        System.currentTimeMillis());
  }

  public boolean start(String id) {
    requireLease();
    return db.jdbc.update(
            "UPDATE astra_outbound SET state='STARTED' WHERE job_id=? AND state='PENDING'", id)
        == 1;
  }

  public void finish(String id, String state, String result) {
    finishJob(id, state, result);
  }

  @Override
  public boolean settled(String id) {
    return Boolean.TRUE.equals(db.jdbc.query(
        "SELECT state FROM astra_outbound WHERE job_id=?",
        rows -> rows.next() && !"PENDING".equals(rows.getString(1)) && !"STARTED".equals(rows.getString(1)),
        id));
  }

  @Override
  public boolean tryFinish(String id, String state, String result) {
    return finishJob(id, state, result) > 0;
  }

  @Override
  public boolean finished(String id, String state, String result) {
    return Boolean.TRUE.equals(db.jdbc.query(
        "SELECT state,result_json FROM astra_outbound WHERE job_id=?",
        rows -> rows.next() && state.equals(rows.getString(1)) && result.equals(rows.getString(2)),
        id));
  }

  private int finishJob(String id, String state, String result) {
    return db.jdbc.update(
        "UPDATE astra_outbound SET state=?,result_json=? WHERE job_id=? AND state"
            + ("REJECTED".equals(state) ? "='PENDING'" : " IN('STARTED','PENDING')"),
        state,
        result,
        id);
  }

  public void cancel(String bot, String owner) {
    db.jdbc.update(
        "UPDATE astra_outbound SET state='CANCELLED' WHERE bot_key=? AND plugin_id=? AND"
            + " state='PENDING'",
        bot,
        owner);
  }

  public void recover(boolean durable) {
    db.transaction.executeWithoutResult(
        tx -> {
          var started =
              db.jdbc.query(
                  "SELECT job_id FROM astra_outbound WHERE state='STARTED'",
                  (r, n) -> r.getString(1));
          for (String id : started)
            db.jdbc.update(
                "UPDATE astra_history SET processing_state='OUTCOME_UNKNOWN' WHERE event_key=?",
                top.hetaoawa.astra.api.Keys.join("outbound", id));
          db.jdbc.update("UPDATE astra_outbound SET state='INTERRUPTED' WHERE state='STARTED'");
          if (!durable) {
            var pending =
                db.jdbc.query(
                    "SELECT job_id FROM astra_outbound WHERE state='PENDING'",
                    (r, n) -> r.getString(1));
            for (String id : pending)
              db.jdbc.update(
                  "UPDATE astra_history SET processing_state='LOST_IN_MEMORY' WHERE event_key=?",
                  top.hetaoawa.astra.api.Keys.join("outbound", id));
            db.jdbc.update("UPDATE astra_outbound SET state='INTERRUPTED' WHERE state='PENDING'");
          }
        });
  }

  public int nextReply(String key, int maximum) {
    return db.transaction.execute(
        tx -> {
          var value =
              db.jdbc.query(
                  "SELECT next_seq FROM astra_reply_sequences WHERE reply_key=?",
                  (r, n) -> r.getInt(1),
                  key);
          if (value.isEmpty()) {
            db.jdbc.update(
                "INSERT INTO astra_reply_sequences(reply_key,next_seq,expires_at) VALUES(?,1,?)",
                key,
                System.currentTimeMillis() + java.time.Duration.ofDays(1).toMillis());
            return 1;
          }
          int next = value.getFirst() + 1;
          if (next > maximum) throw new IllegalStateException("Passive reply quota exhausted");
          if (db.jdbc.update(
                  "UPDATE astra_reply_sequences SET next_seq=? WHERE reply_key=? AND next_seq=?",
                  next,
                  key,
                  next - 1)
              != 1)
            throw new IllegalStateException(
                "Concurrent reply sequence allocation; caller may submit a new request");
          return next;
        });
  }

  public void cleanup(long before) {
    long now = System.currentTimeMillis();
    db.deleteInBatches("astra_reply_contexts", "reply_key", "expires_at<=?", now, null);
    db.deleteInBatches(
        "astra_outbound", "job_id", "created_at<? AND state<>'PENDING' AND state<>'STARTED'", before,
        null);
    db.deleteInBatches("astra_reply_sequences", "reply_key", "expires_at<?", now, null);
  }
}
