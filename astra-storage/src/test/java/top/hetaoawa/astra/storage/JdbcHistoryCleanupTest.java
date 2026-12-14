package top.hetaoawa.astra.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.core.*;

class JdbcHistoryCleanupTest {
  private final AtomicLong nanos = new AtomicLong();
  private final JdbcDatabase db = new JdbcDatabase("sqlite", "jdbc:sqlite::memory:", "", "");
  private final JdbcHistory history = new JdbcHistory(db, true, null, nanos::get);
  private final ChatRef chat = new ChatRef(new BotId("bot", "production"), Scene.GROUP, "group", "");

  @AfterEach
  void close() {
    db.close();
  }

  private void save(String id, String alias, Instant time) {
    history.observe(
        new MessageEvent(
            new EventData(Keys.join(id, alias), "MESSAGE_CREATE", "", chat, null, time, Map.of()),
            new Message(id, alias, "hello", List.of(), false, Map.of())));
  }

  private List<String> aliases() {
    return db.jdbc.queryForList(
        "SELECT index_value FROM astra_message_indexes ORDER BY index_value", String.class);
  }

  private void orphan(String alias) {
    db.jdbc.update(
        "INSERT INTO astra_message_indexes"
            + " (alias_key,chat_key,index_hash,index_value,record_key,observed_event,temporary_flag)"
            + " VALUES(?, 'chat', 'hash', ?, 'missing', 'event', 0)",
        alias, alias);
  }

  @Test
  void deletesAllExpiredAliasesAcrossBatchesAndKeepsLiveAliases() {
    for (int i = 0; i <= JdbcDatabase.CLEANUP_BATCH_SIZE; i++)
      save("old" + i, "alias" + i, Instant.EPOCH);
    save("old0", "extra", Instant.EPOCH);
    save("live", "first", Instant.now());
    save("live", "second", Instant.now());
    assertEquals(JdbcDatabase.CLEANUP_BATCH_SIZE + 4, aliases().size());

    history.cleanup(Duration.ofDays(1));

    assertEquals(List.of("live"), db.jdbc.queryForList("SELECT message_id FROM astra_history", String.class));
    assertEquals(List.of("first", "second"), aliases());
    for (String alias : aliases())
      assertEquals("live", history.findByIndex(chat, alias).orElseThrow().message().id());
  }

  @Test
  void sweepsOnlyAtDailyBoundaryEvenWhenHistoryWasDeleted() {
    // A full sweep would delete these sentinel orphans even on the first cleanup.
    for (int i = 0; i <= JdbcDatabase.CLEANUP_BATCH_SIZE; i++) orphan("missing" + i);
    save("old", "expired", Instant.EPOCH);
    save("live", "keep", Instant.now());
    history.cleanup(Duration.ofDays(1));
    assertTrue(history.find(chat, "old", null).isEmpty());
    assertEquals(JdbcDatabase.CLEANUP_BATCH_SIZE + 2, aliases().size());

    nanos.set(Duration.ofDays(1).toNanos() - 1);
    history.cleanup(Duration.ZERO);
    assertEquals(JdbcDatabase.CLEANUP_BATCH_SIZE + 2, aliases().size());
    nanos.incrementAndGet();
    history.cleanup(Duration.ZERO);
    assertEquals(List.of("keep"), aliases());

    orphan("new");
    save("another", "expired-again", Instant.EPOCH);
    history.cleanup(Duration.ofDays(1));
    assertEquals(List.of("keep", "new"), aliases());
    nanos.addAndGet(Duration.ofDays(1).toNanos());
    history.cleanup(Duration.ZERO);
    assertEquals(List.of("keep"), aliases());
  }

  @Test
  void rollsBackAliasesIfHistoryDeleteFails() {
    save("old", "alias", Instant.EPOCH);
    db.jdbc.execute(
        "CREATE TRIGGER fail_delete BEFORE DELETE ON astra_history"
            + " BEGIN SELECT RAISE(ABORT, 'failed'); END");
    assertThrows(DataAccessException.class, () -> history.cleanup(Duration.ofDays(1)));
    assertTrue(history.findByIndex(chat, "alias").isPresent());
  }
}
