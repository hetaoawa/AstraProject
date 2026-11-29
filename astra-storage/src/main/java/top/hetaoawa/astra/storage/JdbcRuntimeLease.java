package top.hetaoawa.astra.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A dataset is owned by one framework process. Lease loss fences ingress and business execution.
 */
public final class JdbcRuntimeLease implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(JdbcRuntimeLease.class);
  private static final Duration DEFAULT_TTL = Duration.ofSeconds(45);
  private static final Duration DEFAULT_RENEW_INTERVAL = Duration.ofSeconds(15);

  private final JdbcDatabase db;
  private final String owner = UUID.randomUUID().toString();
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
  private boolean valid = true;
  private volatile long leaseUntil;

  public JdbcRuntimeLease(JdbcDatabase db) {
    this(db, DEFAULT_TTL, DEFAULT_RENEW_INTERVAL);
  }

  public JdbcRuntimeLease(JdbcDatabase db, Duration ttl, Duration renewInterval) {
    if (ttl == null
        || renewInterval == null
        || ttl.isZero()
        || ttl.isNegative()
        || renewInterval.isZero()
        || renewInterval.isNegative()
        || !renewInterval.minus(ttl).isNegative())
      throw new IllegalArgumentException("Positive lease TTL > renew interval required");
    this.db = db;
    long ttlMillis = ttl.toMillis();
    long renewMillis = renewInterval.toMillis();
    long now = System.currentTimeMillis();
    long initialExpiry = now + ttlMillis;
    boolean acquired =
        db.transaction.execute(
            tx -> {
              var rows =
                  db.jdbc.query(
                      "SELECT owner_id,expires_at FROM astra_runtime_lock WHERE lock_id=1",
                      (r, n) -> r.getLong(2));
              if (rows.isEmpty()) {
                db.jdbc.update(
                    "INSERT INTO astra_runtime_lock(lock_id,owner_id,expires_at) VALUES(1,?,?)",
                    owner,
                    initialExpiry);
                return true;
              }
              return db.jdbc.update(
                      "UPDATE astra_runtime_lock SET owner_id=?,expires_at=? WHERE lock_id=1 AND"
                          + " expires_at<?",
                      owner,
                      initialExpiry,
                      now)
                  == 1;
            });
    if (!acquired) {
      timer.shutdownNow();
      throw new IllegalStateException(
          "This Astra database is already owned by another runtime; use a separate database and"
              + " Redis namespace");
    }
    this.leaseUntil = initialExpiry;
    timer.scheduleAtFixedRate(() -> renew(ttlMillis), renewMillis, renewMillis, TimeUnit.MILLISECONDS);
  }

  private void renew(long ttlMillis) {
    if (!valid()) return;
    try {
      long nextExpiry = db.transaction.execute(
          tx -> {
            if (!valid()) return 0L;
            // Check the deadline after waiting for both the JDBC connection and the database lock.
            if (!lockOwnedRow()) {
              invalidate("database ownership was lost");
              return 0L;
            }
            if (!valid()) return 0L;
            long now = System.currentTimeMillis();
            long expiresAt = now + ttlMillis;
            if (db.jdbc.update(
                    "UPDATE astra_runtime_lock SET expires_at=? WHERE lock_id=1 AND owner_id=? AND"
                        + " expires_at>?",
                    expiresAt, owner, now) != 1) {
              invalidate("database lease had already expired");
              return 0L;
            }
            if (!valid()) {
              tx.setRollbackOnly();
              return 0L;
            }
            return expiresAt;
          });
      if (nextExpiry > 0) publishRenewal(nextExpiry);
    } catch (RuntimeException error) {
      if (timer.isShutdown()) return;
      LOG.warn("Database runtime lease renewal failed. Last known expiry {}",
          Instant.ofEpochMilli(leaseUntil), error);
      valid();
    }
  }

  private boolean lockOwnedRow() {
    if (db.dialect.equals("sqlite")) {
      // This write acquires SQLite's writer lock without changing the lease deadline.
      return db.jdbc.update(
          "UPDATE astra_runtime_lock SET expires_at=expires_at WHERE lock_id=1 AND owner_id=?",
          owner) == 1;
    }
    return !db.jdbc.queryForList(
        "SELECT lock_id FROM astra_runtime_lock WHERE lock_id=1 AND owner_id=? FOR UPDATE",
        Integer.class, owner).isEmpty();
  }

  private synchronized void publishRenewal(long nextExpiry) {
    if (valid()) leaseUntil = nextExpiry;
  }

  public synchronized boolean valid() {
    if (valid && System.currentTimeMillis() >= leaseUntil) invalidate("last known lease expired");
    return valid;
  }

  private synchronized void invalidate(String reason) {
    if (!valid) return;
    valid = false;
    LOG.error("Database runtime lease lost ({}). Last known expiry {}. Event intake and"
        + " outbound requests require a runtime restart", reason, Instant.ofEpochMilli(leaseUntil));
  }

  public void close() {
    synchronized (this) {
      valid = false;
    }
    timer.shutdownNow();
    db.jdbc.update("DELETE FROM astra_runtime_lock WHERE lock_id=1 AND owner_id=?", owner);
  }
}
