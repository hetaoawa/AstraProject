package top.hetaoawa.astra.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import top.hetaoawa.astra.storage.JdbcDatabase;
import top.hetaoawa.astra.storage.JdbcLedger;
import top.hetaoawa.astra.storage.JdbcRuntimeLease;

class SqliteMaintenanceTest {
  @TempDir Path temp;

  @Test
  void versionSevenUpgradeAddsIndexesUsedByTheExpiryQueries() {
    try (var db = open("upgrade.db")) {
      db.jdbc.execute("ALTER TABLE astra_reply_contexts DROP COLUMN rejected");
      db.jdbc.execute("DROP INDEX astra_quotas_expires");
      db.jdbc.execute("DROP INDEX astra_rate_state_expires");
      db.jdbc.update("UPDATE astra_schema_version SET version=7");
    }
    try (var db = open("upgrade.db")) {
      assertEquals(9, db.jdbc.queryForObject("SELECT version FROM astra_schema_version", Integer.class));
      var quotaPlan = db.jdbc.queryForList(
          "EXPLAIN QUERY PLAN SELECT quota_key FROM astra_quotas WHERE expires_at<=? LIMIT 256", 1);
      var ratePlan = db.jdbc.queryForList(
          "EXPLAIN QUERY PLAN SELECT state_key FROM astra_rate_state WHERE expires_at<=? LIMIT 256", 1);
      assertTrue(quotaPlan.toString().contains("astra_quotas_expires"), quotaPlan.toString());
      assertTrue(ratePlan.toString().contains("astra_rate_state_expires"), ratePlan.toString());
    }
  }

  @Test
  void cleanupCommitsEachBatchAndRollsBackHandlerDeletesWhenTheParentDeleteFails() {
    try (var db = open("cleanup.db")) {
      db.jdbc.execute(
          """
          WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<600)
          INSERT INTO astra_events(event_key,chat_key,state,created_at,completed_at)
          SELECT 'done-'||n,'chat','DONE',0,1 FROM ids
          """);
      db.jdbc.update(
          "INSERT INTO astra_events(event_key,chat_key,state,created_at,completed_at) VALUES"
              + "('pending','chat','PENDING',0,1),('recent','chat','DONE',0,2)");
      db.jdbc.update(
          "INSERT INTO astra_handlers(event_key,handler_key,plugin_id,position,state,error_text)"
              + " SELECT event_key,'handler','plugin',0,'SUCCESS','' FROM astra_events");
      db.jdbc.execute("CREATE TABLE delete_count(n INTEGER NOT NULL)");
      db.jdbc.update("INSERT INTO delete_count VALUES(0)");
      db.jdbc.execute(
          """
          CREATE TRIGGER stop_cleanup BEFORE DELETE ON astra_events BEGIN
            UPDATE delete_count SET n=n+1;
            SELECT CASE WHEN (SELECT n FROM delete_count)>256 THEN RAISE(ABORT,'stop cleanup') END;
          END
          """);

      var ledger = new JdbcLedger(db);
      assertThrows(DataAccessException.class, () -> ledger.cleanup(2));
      assertEquals(256, db.jdbc.queryForObject("SELECT n FROM delete_count", Integer.class));
      assertEquals(346, count(db, "astra_events"));
      assertEquals(346, count(db, "astra_handlers"));

      db.jdbc.execute("DROP TRIGGER stop_cleanup");
      ledger.cleanup(2);
      assertEquals(
          List.of("pending", "recent"),
          db.jdbc.queryForList("SELECT event_key FROM astra_events ORDER BY event_key", String.class));
      assertEquals(2, count(db, "astra_handlers"));
    }
  }

  @Test
  void leaseRenewsAfterAShortPoolTimeout() throws Exception {
    try (var db = open("pool-timeout.db")) {
      var pool = pool(db);
      var timeout = new CountDownLatch(1);
      pool.setMetricsTrackerFactory((poolName, stats) -> new IMetricsTracker() {
        @Override
        public void recordConnectionTimeout() {
          timeout.countDown();
        }
      });

      try (var lease = new JdbcRuntimeLease(db, Duration.ofSeconds(25), Duration.ofMillis(500))) {
        long originalExpiry = expiry(db);
        try (var held = pool.getConnection()) {
          assertTrue(timeout.await(15, TimeUnit.SECONDS), "Renewal never timed out");
          assertTrue(lease.valid());
        }
        await(() -> expiry(db) > originalExpiry);
        assertTrue(lease.valid());
      }
    }
  }

  @Test
  void waitingForThePoolCannotReviveAnExpiredLease() throws Exception {
    try (var db = open("pool-expiry.db");
        var lease = new JdbcRuntimeLease(db, Duration.ofSeconds(2), Duration.ofMillis(300))) {
      var pool = pool(db);
      var renewalReturned = watchRenewalConnectionReturn(pool);
      long originalExpiry = expiry(db);
      try (var held = pool.getConnection()) {
        await(() -> pool.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);
        await(() -> System.currentTimeMillis() > originalExpiry + 50);
      }
      assertTrue(renewalReturned.await(3, TimeUnit.SECONDS));
      assertExpiredAndReplaceable(db, lease, originalExpiry);
    }
  }

  @Test
  void waitingForTheSqliteWriterLockCannotReviveAnExpiredLease() throws Exception {
    String url = "jdbc:sqlite:" + temp.resolve("write-lock.db");
    try (var db = new JdbcDatabase("sqlite", url, "", "");
        var lease = new JdbcRuntimeLease(db, Duration.ofSeconds(2), Duration.ofMillis(300));
        var writer = DriverManager.getConnection(url)) {
      var renewalReturned = watchRenewalConnectionReturn(pool(db));
      long originalExpiry = expiry(db);
      writer.setAutoCommit(false);
      try (var statement = writer.createStatement()) {
        statement.executeUpdate("UPDATE astra_runtime_lock SET expires_at=expires_at WHERE lock_id=1");
        await(() -> pool(db).getHikariPoolMXBean().getActiveConnections() == 1);
        await(() -> System.currentTimeMillis() > originalExpiry + 50);
      } finally {
        writer.rollback();
      }
      assertTrue(renewalReturned.await(3, TimeUnit.SECONDS));
      assertExpiredAndReplaceable(db, lease, originalExpiry);
    }
  }

  private JdbcDatabase open(String name) {
    return new JdbcDatabase("sqlite", "jdbc:sqlite:" + temp.resolve(name), "", "");
  }

  private static HikariDataSource pool(JdbcDatabase db) {
    return (HikariDataSource) db.jdbc.getDataSource();
  }

  private static CountDownLatch watchRenewalConnectionReturn(HikariDataSource pool) {
    var returned = new CountDownLatch(1);
    pool.setMetricsTrackerFactory((poolName, stats) -> new IMetricsTracker() {
      @Override
      public void recordConnectionUsageMillis(long millis) {
        boolean renewal = StackWalker.getInstance().walk(
            frames -> frames.anyMatch(frame -> frame.getClassName().equals(JdbcRuntimeLease.class.getName())
                && frame.getMethodName().equals("renew")));
        if (renewal) returned.countDown();
      }
    });
    return returned;
  }

  private static int count(JdbcDatabase db, String table) {
    return db.jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }

  private static long expiry(JdbcDatabase db) {
    return db.jdbc.queryForObject("SELECT expires_at FROM astra_runtime_lock WHERE lock_id=1", Long.class);
  }

  private static void assertExpiredAndReplaceable(
      JdbcDatabase db, JdbcRuntimeLease oldLease, long originalExpiry) {
    assertEquals(originalExpiry, expiry(db));
    assertFalse(oldLease.valid());
    try (var replacement = new JdbcRuntimeLease(db)) {
      assertTrue(replacement.valid());
      assertFalse(oldLease.valid());
    }
  }

  private static void await(BooleanSupplier ready) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (!ready.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "Timed out waiting for SQLite test condition");
      Thread.sleep(20);
    }
  }
}
