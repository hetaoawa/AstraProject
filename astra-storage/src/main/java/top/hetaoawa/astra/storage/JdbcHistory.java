package top.hetaoawa.astra.storage;

import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.springframework.transaction.TransactionStatus;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;

public final class JdbcHistory implements History, ObservationStore {
  private static final long ORPHAN_INDEX_SWEEP_INTERVAL_NANOS = Duration.ofDays(1).toNanos();

  private record ExistingHistory(
      String recordKey,
      String messageIndex,
      String processingState,
      boolean recalled,
      Long recalledAt,
      boolean recallApi,
      boolean recallNotice) {}

  private final JdbcDatabase db;
  private final boolean enabled;
  private final EventCodec codec;
  private final Object[] messageLocks = new Object[64];
  private final LongSupplier nanoTime;
  private long lastOrphanIndexSweepNanos;

  public JdbcHistory(JdbcDatabase db, boolean enabled) {
    this(db, enabled, null);
  }

  public JdbcHistory(JdbcDatabase db, boolean enabled, EventCodec codec) {
    this(db, enabled, codec, System::nanoTime);
  }

  JdbcHistory(JdbcDatabase db, boolean enabled, EventCodec codec, LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    // Allow a full interval after startup before the first maintenance scan.
    this.lastOrphanIndexSweepNanos = nanoTime.getAsLong();
    this.db = db;
    this.enabled = enabled;
    this.codec = codec;
    Arrays.setAll(messageLocks, i -> new Object());
  }

  private void writeMessage(ChatRef chat, String messageId, Consumer<TransactionStatus> write) {
    int stripe = Math.floorMod(Objects.hash(chat.key(), messageId), messageLocks.length);
    synchronized (messageLocks[stripe]) {
      db.transaction.executeWithoutResult(write);
    }
  }

  public boolean enabled() {
    return enabled;
  }

  private void requireEnabled() {
    if (!enabled) throw new HistoryDisabledException();
  }

  private String encodeMessage(ChatRef chat, String eventKey, Message message, boolean outgoing) {
    String encoded = codec == null ? null : codec.encodeMessage(chat, eventKey, message, outgoing);
    if (encoded == null) encoded = JsonSupport.write(message);
    return JsonSupport.compressIfBeneficial(encoded);
  }

  private Message decodeMessage(ChatRef chat, String eventKey, String stored) {
    String json = JsonSupport.decompressIfNeeded(stored);
    if (codec != null) {
      Message decoded = codec.decodeMessage(chat, eventKey, json);
      if (decoded != null) return decoded;
    }
    return JsonSupport.read(json, Message.class);
  }

  private MessageRecord record(java.sql.ResultSet r) throws java.sql.SQLException {
    ChatRef chat = JsonSupport.read(r.getString("chat_json"), ChatRef.class);
    String actorJson = r.getString("actor_json");
    String eventKey = r.getString("event_key");
    return new MessageRecord(
        chat,
        actorJson == null ? null : JsonSupport.read(actorJson, Identity.class),
        decodeMessage(chat, eventKey, r.getString("message_json")),
        Instant.ofEpochMilli(r.getLong("occurred_at")),
        r.getInt("outgoing_flag") != 0,
        r.getInt("recalled_flag") != 0,
        r.getObject("recalled_at") == null ? null : Instant.ofEpochMilli(r.getLong("recalled_at")),
        r.getString("processing_state"),
        r.getString("record_key"),
        sources(r));
  }

  private Set<RecallSource> sources(java.sql.ResultSet r) throws java.sql.SQLException {
    var sources = EnumSet.noneOf(RecallSource.class);
    if (r.getInt("recall_api_flag") != 0) sources.add(RecallSource.API_SUCCESS);
    if (r.getInt("recall_notice_flag") != 0) sources.add(RecallSource.PLATFORM_NOTICE);
    return sources;
  }

  public Optional<MessageRecord> findByIndex(ChatRef chat, String index) {
    requireEnabled();
    if (index == null || index.isBlank())
      throw new IllegalArgumentException("Nonempty message index required");
    return db
        .jdbc
        .query(
            "SELECT h.* FROM astra_history h JOIN astra_message_indexes i ON"
                + " h.record_key=i.record_key AND h.chat_key=i.chat_key"
                + " WHERE i.chat_key=? AND i.index_hash=? ORDER BY"
                + " h.occurred_at DESC,h.record_key DESC LIMIT 1",
            (r, n) -> record(r),
            chat.key(),
            Keys.join(index))
        .stream()
        .findFirst();
  }

  public Optional<Context> context(ContextQuery q) {
    requireEnabled();
    var anchor =
        q.messageId() == null
            ? findByIndex(q.chat(), q.index())
            : find(q.chat(), q.messageId(), q.index());
    return anchor.map(a -> new Context(a, neighbors(q, a, true), neighbors(q, a, false)));
  }

  private List<MessageRecord> neighbors(ContextQuery q, MessageRecord anchor, boolean before) {
    int count = before ? q.before() : q.after();
    if (count == 0) return List.of();
    String op = before ? "<" : ">", order = before ? "DESC" : "ASC";
    String sql =
        "SELECT * FROM astra_history WHERE chat_key=? AND (occurred_at"
            + op
            + "? OR (occurred_at=? AND record_key"
            + op
            + "?))";
    var args =
        new ArrayList<Object>(
            List.of(
                q.chat().key(),
                anchor.occurredAt().toEpochMilli(),
                anchor.occurredAt().toEpochMilli(),
                anchor.recordKey()));
    if (q.actor() != null) {
      sql += " AND actor_key=?";
      args.add(q.actor().key());
    }
    if (q.direction() != Direction.ANY) {
      sql += " AND outgoing_flag=?";
      args.add(q.direction() == Direction.OUTBOUND ? 1 : 0);
    }
    sql += " ORDER BY occurred_at " + order + ",record_key " + order + " LIMIT ?";
    args.add(count);
    var rows = new ArrayList<>(db.jdbc.query(sql, (r, n) -> record(r), args.toArray()));
    if (before) Collections.reverse(rows);
    return List.copyOf(rows);
  }

  public Optional<MessageRecord> find(ChatRef chat, String id, String index) {
    requireEnabled();
    if (index == null)
      return db
          .jdbc
          .query(
              "SELECT * FROM astra_history WHERE chat_key=? AND message_id=? ORDER BY occurred_at"
                  + " DESC,record_key DESC LIMIT 1",
              (r, n) -> record(r),
              chat.key(),
              id)
          .stream()
          .findFirst();
    if (index.isBlank())
      return db
          .jdbc
          .query(
              "SELECT * FROM astra_history WHERE chat_key=? AND message_id=? AND message_index=''",
              (r, n) -> record(r),
              chat.key(),
              id)
          .stream()
          .findFirst();
    return findByIndex(chat, index).filter(r -> r.message().id().equals(id));
  }

  public Page<MessageRecord> search(Query q) {
    requireEnabled();
    JdbcDirectory.validatePage(q.offset(), q.limit());
    String sql = "SELECT * FROM astra_history WHERE bot_key=?";
    var args = new ArrayList<Object>(List.of(q.bot().key()));
    if (q.chat() != null) {
      if (!q.chat().bot().equals(q.bot())) throw new IllegalArgumentException("Chat bot mismatch");
      sql += " AND chat_key=?";
      args.add(q.chat().key());
    }
    if (q.actor() != null) {
      if (!q.actor().bot().equals(q.bot()))
        throw new IllegalArgumentException("Actor bot mismatch");
      sql += " AND actor_key=?";
      args.add(q.actor().key());
    }
    if (q.from() != null) {
      sql += " AND occurred_at>=?";
      args.add(q.from().toEpochMilli());
    }
    if (q.to() != null) {
      sql += " AND occurred_at<=?";
      args.add(q.to().toEpochMilli());
    }
    if (q.recalled() != null) {
      sql += " AND recalled_flag=?";
      args.add(q.recalled() ? 1 : 0);
    }
    if (q.direction() != Direction.ANY) {
      sql += " AND outgoing_flag=?";
      args.add(q.direction() == Direction.OUTBOUND ? 1 : 0);
    }
    sql += " ORDER BY occurred_at DESC,record_key DESC LIMIT ? OFFSET ?";
    args.add(q.limit() + 1);
    args.add(q.offset());
    var rows = db.jdbc.query(sql, (r, n) -> record(r), args.toArray());
    return new Page<>(
        rows.stream().limit(q.limit()).toList(), q.offset(), q.limit(), rows.size() > q.limit());
  }

  public void observe(Event e) {
    if (!enabled) return;
    if (e instanceof MessageEvent m) save(m, false);
    else if (e instanceof MessageRecallEvent r
        && (e.chat().scene() == Scene.CHANNEL || e.chat().scene() == Scene.CHANNEL_DM))
      markRecall(r);
  }

  public void save(MessageEvent e, boolean outgoing) {
    if (!enabled) return;
    var m = e.message();
    String encodedMessage = encodeMessage(e.chat(), e.key(), m, outgoing);
    String chatJson = JsonSupport.write(e.chat());
    String actorKey = e.actor() == null ? null : e.actor().key();
    String actorJson = e.actor() == null ? null : JsonSupport.write(e.actor());
    long occurredAt = e.data().occurredAt().toEpochMilli();
    String state = outgoing ? "SENT" : "RECEIVED";
    writeMessage(
        e.chat(), m.id(),
        tx -> {
          var matches =
              db.jdbc.query(
                  "SELECT record_key,message_index,processing_state,recalled_flag,recalled_at,"
                      + "recall_api_flag,recall_notice_flag FROM astra_history WHERE chat_key=? AND"
                      + " message_id=? ORDER BY occurred_at DESC,record_key DESC",
                  (r, n) ->
                      new ExistingHistory(
                          r.getString(1),
                          r.getString(2),
                          r.getString(3),
                          r.getInt(4) != 0,
                          r.getObject(5) == null ? null : r.getLong(5),
                          r.getInt(6) != 0,
                          r.getInt(7) != 0),
                  e.chat().key(),
                  m.id());
          boolean hasExisting = !matches.isEmpty();
          String key =
              hasExisting
                  ? matches.getFirst().recordKey()
                  : Keys.join(e.chat().key(), m.id(), m.index());
          boolean anyRecalled = false;
          Long recalledAt = null;
          boolean recallApi = false;
          boolean recallNotice = false;
          List<String> placeholderKeys = null;
          for (var row : matches) {
            if (row.recalled()) {
              anyRecalled = true;
              if (recalledAt == null && row.recalledAt() != null) recalledAt = row.recalledAt();
              recallApi |= row.recallApi();
              recallNotice |= row.recallNotice();
            }
            if (!m.index().isBlank()
                && row.messageIndex().isEmpty()
                && "RECALL_PLACEHOLDER".equals(row.processingState())
                && !row.recordKey().equals(key)) {
              if (placeholderKeys == null) placeholderKeys = new ArrayList<>();
              placeholderKeys.add(row.recordKey());
            }
          }
          if (!hasExisting)
            db.jdbc.update(
                "INSERT INTO"
                    + " astra_history(record_key,event_key,bot_key,chat_key,chat_json,actor_key,"
                    + "actor_json,message_id,message_index,message_json,occurred_at,outgoing_flag,"
                    + "recalled_flag,recalled_at,recall_api_flag,recall_notice_flag,"
                    + "processing_state)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                key,
                e.key(),
                e.bot().key(),
                e.chat().key(),
                chatJson,
                actorKey,
                actorJson,
                m.id(),
                m.index(),
                encodedMessage,
                occurredAt,
                outgoing ? 1 : 0,
                anyRecalled ? 1 : 0,
                recalledAt,
                recallApi ? 1 : 0,
                recallNotice ? 1 : 0,
                state);
          else
            db.jdbc.update(
                "UPDATE astra_history SET"
                    + " message_json=?,message_index=?,actor_key=?,actor_json=?,occurred_at=?,"
                    + "event_key=?,outgoing_flag=CASE WHEN outgoing_flag=1 OR ?=1 THEN 1 ELSE 0"
                    + " END,recalled_flag=CASE WHEN recalled_flag=1 OR ?=1 THEN 1 ELSE 0"
                    + " END,recalled_at=COALESCE(recalled_at,?),recall_api_flag=CASE WHEN"
                    + " recall_api_flag=1 OR ?=1 THEN 1 ELSE 0 END,recall_notice_flag=CASE WHEN"
                    + " recall_notice_flag=1 OR ?=1 THEN 1 ELSE 0 END,processing_state=CASE WHEN"
                    + " processing_state='RECALL_PLACEHOLDER' THEN ? ELSE processing_state END"
                    + " WHERE record_key=?",
                encodedMessage,
                m.index(),
                actorKey,
                actorJson,
                occurredAt,
                e.key(),
                outgoing ? 1 : 0,
                anyRecalled ? 1 : 0,
                recalledAt,
                recallApi ? 1 : 0,
                recallNotice ? 1 : 0,
                state,
                key);
          if (placeholderKeys != null)
            for (String placeholderKey : placeholderKeys)
              db.jdbc.update(
                  "UPDATE astra_message_indexes SET record_key=? WHERE record_key=?",
                  key,
                  placeholderKey);
          if (!m.index().isBlank()) index(e.chat(), m.index(), key, e.key());
          // Existing placeholders are filled in place, keeping every observed index alias.
        });
  }

  private void markRecall(MessageRecallEvent e) {
    markRecall(e.chat(), e.messageId(), e.messageIndex(), e.data().occurredAt(), e.key(), false);
  }

  public void recallSucceeded(ChatRef chat, String messageId, Instant time, String eventKey) {
    if (enabled) markRecall(chat, messageId, "", time, eventKey, true);
  }

  /** Records an already-recalled API outcome without a recall timestamp. */
  public void observeAlreadyRecalled(ChatRef chat, String messageId) {
    if (enabled)
      markRecall(chat, messageId, "", null, Keys.join("api-recalled", chat.key(), messageId), true);
  }

  private void index(ChatRef chat, String value, String recordKey, String eventKey) {
    String key = Keys.join(chat.key(), value);
    if (db.jdbc.update(
            "UPDATE astra_message_indexes SET record_key=?,observed_event=? WHERE alias_key=?",
            recordKey,
            eventKey,
            key)
        == 0)
      db.jdbc.update(
          "INSERT INTO"
              + " astra_message_indexes(alias_key,chat_key,index_hash,index_value,record_key,observed_event,temporary_flag)"
              + " VALUES(?,?,?,?,?,?,?)",
          key,
          chat.key(),
          Keys.join(value),
          value,
          recordKey,
          eventKey,
          value.startsWith("TMP_") ? 1 : 0);
  }

  private void markRecall(
      ChatRef chat,
      String messageId,
      String messageIndex,
      Instant time,
      String eventKey,
      boolean api) {
    Long recalledAt = time == null ? null : time.toEpochMilli();
    long observedAt = time == null ? System.currentTimeMillis() : recalledAt;
    writeMessage(
        chat,
        messageId,
        tx -> {
          int count =
              db.jdbc.update(
                  "UPDATE astra_history SET recalled_flag=1,"
                      + (api ? "recall_api_flag" : "recall_notice_flag")
                      + "=1,recalled_at=COALESCE(recalled_at,?)"
                      + " WHERE chat_key=? AND message_id=?",
                  recalledAt,
                  chat.key(),
                  messageId);
          if (count == 0) {
            // MySQL can report zero changed rows for an idempotent update.
            if (!db.jdbc
                .queryForList(
                    "SELECT 1 FROM astra_history WHERE chat_key=? AND message_id=? LIMIT 1",
                    Integer.class,
                    chat.key(),
                    messageId)
                .isEmpty()) return;
            String index = messageIndex == null ? "" : messageIndex;
            var m = new Message(messageId, index, "", List.of(), false, Map.of());
            db.jdbc.update(
                "INSERT INTO"
                    + " astra_history(record_key,event_key,bot_key,chat_key,chat_json,actor_key,actor_json,message_id,message_index,message_json,occurred_at,outgoing_flag,recalled_flag,recalled_at,processing_state)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,0,1,?,'RECALL_PLACEHOLDER')",
                Keys.join(chat.key(), messageId, index),
                eventKey,
                chat.bot().key(),
                chat.key(),
                JsonSupport.write(chat),
                null,
                null,
                messageId,
                index,
                JsonSupport.write(m),
                observedAt,
                recalledAt);
            db.jdbc.update(
                "UPDATE astra_history SET "
                    + (api ? "recall_api_flag" : "recall_notice_flag")
                    + "=1 WHERE chat_key=? AND message_id=?",
                chat.key(),
                messageId);
            if (!index.isBlank())
              index(chat, index, Keys.join(chat.key(), messageId, index), eventKey);
          }
        });
  }

  public void saveStream(MessageEvent event, String mode) {
    if (!enabled) return;
    writeMessage(
        event.chat(), event.message().id(),
        tx -> {
          var previous = find(event.chat(), event.message().id(), null);
          String key =
              previous
                  .map(MessageRecord::recordKey)
                  .orElse(
                      Keys.join(event.chat().key(), event.message().id(), event.message().index()));
          var latest =
              db.jdbc.query(
                  "SELECT event_key FROM astra_history WHERE record_key=?",
                  (r, n) -> r.getString(1),
                  key);
          if (!latest.isEmpty() && latest.getFirst().equals(event.key())) return;
          Object state = event.data().raw().get("input_state");
          boolean emptyTail = mode.equals("replace") && event.message().text().isEmpty()
              && state instanceof Number value && (value.intValue() == 11 || value.intValue() == 20);
          if ((mode.equals("append") || emptyTail) && previous.isPresent()) {
            var before = previous.get().message();
            var segments = new ArrayList<>(before.segments());
            segments.addAll(event.message().segments());
            var merged =
                new Message(
                    event.message().id(),
                    event.message().index(),
                    before.text() + event.message().text(),
                    segments,
                    false,
                    event.message().raw());
            save(new MessageEvent(event.data(), merged), true);
          } else save(event, true);
        });
  }

  public void status(String eventKey, String state) {
    if (enabled)
      db.jdbc.update(
          "UPDATE astra_history SET processing_state=? WHERE event_key=?", state, eventKey);
  }

  public void removeAttempt(String eventKey, String id) {
    if (enabled)
      db.jdbc.update(
          "DELETE FROM astra_history WHERE event_key=? AND message_id=? AND outgoing_flag=1",
          eventKey,
          id);
  }

  public void cleanup(Duration retention) {
    if (!enabled) return;
    if (!retention.isNegative() && !retention.isZero())
      db.deleteInBatches(
          "astra_history", "record_key", "occurred_at<?",
          Instant.now().minus(retention).toEpochMilli(), "astra_message_indexes");
    sweepOrphanIndexesIfDue();
  }

  private synchronized void sweepOrphanIndexesIfDue() {
    if (nanoTime.getAsLong() - lastOrphanIndexSweepNanos < ORPHAN_INDEX_SWEEP_INTERVAL_NANOS) return;
    if (sweepOrphanIndexes()) lastOrphanIndexSweepNanos = nanoTime.getAsLong();
  }

  private boolean sweepOrphanIndexes() {
    String after = null;
    while (!Thread.currentThread().isInterrupted()) {
      String page = "SELECT alias_key FROM astra_message_indexes"
          + (after == null ? "" : " WHERE alias_key>?")
          + " ORDER BY alias_key LIMIT " + JdbcDatabase.CLEANUP_BATCH_SIZE;
      var keys =
          after == null
              ? db.jdbc.queryForList(page, String.class)
              : db.jdbc.queryForList(page, String.class, after);
      if (keys.isEmpty()) return true;
      db.jdbc.update(
          "DELETE FROM astra_message_indexes WHERE alias_key IN (" + JdbcDatabase.placeholders(keys.size())
              + ") AND NOT EXISTS(SELECT 1 FROM astra_history h WHERE"
              + " h.record_key=astra_message_indexes.record_key)",
          keys.toArray());
      if (keys.size() < JdbcDatabase.CLEANUP_BATCH_SIZE) return true;
      after = keys.getLast();
    }
    return false;
  }
}
