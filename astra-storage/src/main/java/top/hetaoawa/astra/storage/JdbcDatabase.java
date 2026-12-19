package top.hetaoawa.astra.storage;

import com.zaxxer.hikari.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;

public final class JdbcDatabase implements AutoCloseable {
  static final int CLEANUP_BATCH_SIZE = 256;
  private final HikariDataSource source;
  public final JdbcTemplate jdbc;
  public final TransactionTemplate transaction;
  public final String dialect;

  public JdbcDatabase(String dialect, String url, String user, String password) {
    this.dialect = dialect.toLowerCase(Locale.ROOT);
    if (!Set.of("sqlite", "postgresql", "mysql").contains(this.dialect))
      throw new IllegalArgumentException("Unsupported database");
    HikariConfig c = new HikariConfig();
    c.setJdbcUrl(url);
    if (user != null && !user.isBlank()) c.setUsername(user);
    if (password != null) c.setPassword(password);
    c.setMaximumPoolSize(this.dialect.equals("sqlite") ? 1 : 8);
    c.setPoolName("astra-store");
    c.setConnectionTimeout(10000);
    if (this.dialect.equals("sqlite")) c.setConnectionInitSql("PRAGMA busy_timeout=10000");
    if (this.dialect.equals("mysql")) {
      addMysqlPropertyIfAbsent(c, url, "useLocalSessionState", "true");
      addMysqlPropertyIfAbsent(c, url, "cachePrepStmts", "true");
      addMysqlPropertyIfAbsent(c, url, "prepStmtCacheSize", "250");
      addMysqlPropertyIfAbsent(c, url, "prepStmtCacheSqlLimit", "2048");
    }
    source = new HikariDataSource(c);
    jdbc = new JdbcTemplate(source);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    if (this.dialect.equals("sqlite")) {
      jdbc.execute("PRAGMA journal_mode=WAL");
      jdbc.execute("PRAGMA synchronous=FULL");
      jdbc.execute("PRAGMA foreign_keys=ON");
    }
    migrate();
  }

  private void migrate() {
    jdbc.execute(
        "CREATE TABLE IF NOT EXISTS astra_schema_version(version INTEGER NOT NULL PRIMARY KEY)");
    var v = jdbc.query("SELECT version FROM astra_schema_version", (rs, n) -> rs.getInt(1));
    if (v.size() > 1 || !v.isEmpty() && (v.getFirst() < 1 || v.getFirst() > 9))
      throw new IllegalStateException("Unsupported Astra schema version");
    int current = v.isEmpty() ? 0 : v.getFirst();
    if (current == 0) {
      script("V1__framework.sql");
      jdbc.update("INSERT INTO astra_schema_version(version) VALUES(1)");
      current = 1;
    }
    if (current == 1) {
      script("V2__history_and_retention.sql");
      var rows =
          jdbc.query(
              "SELECT record_key,chat_key,message_index,event_key FROM astra_history WHERE"
                  + " message_index<>'' ORDER BY occurred_at,record_key",
              (r, n) ->
                  new String[] {r.getString(1), r.getString(2), r.getString(3), r.getString(4)});
      for (var row : rows) {
        String key = top.hetaoawa.astra.api.Keys.join(row[1], row[2]);
        if (jdbc.update(
                "UPDATE astra_message_indexes SET record_key=?,observed_event=? WHERE alias_key=?",
                row[0],
                row[3],
                key)
            == 0)
          jdbc.update(
              "INSERT INTO"
                  + " astra_message_indexes(alias_key,chat_key,index_hash,index_value,record_key,observed_event,temporary_flag)"
                  + " VALUES(?,?,?,?,?,?,?)",
              key,
              row[1],
              top.hetaoawa.astra.api.Keys.join(row[2]),
              row[2],
              row[0],
              row[3],
              row[2].startsWith("TMP_") ? 1 : 0);
      }
      jdbc.update(
          "UPDATE astra_reply_sequences SET expires_at=? WHERE expires_at=0",
          System.currentTimeMillis() + java.time.Duration.ofDays(1).toMillis());
      jdbc.update(
          "UPDATE astra_events SET completed_at=? WHERE state<>'PENDING' AND completed_at IS NULL",
          System.currentTimeMillis());
      jdbc.update("UPDATE astra_schema_version SET version=2 WHERE version=1");
      current = 2;
    }
    if (current == 2) {
      script("V3__event_archive.sql");
      jdbc.update("UPDATE astra_schema_version SET version=3 WHERE version=2");
      current = 3;
    }
    if (current == 3) {
      script("V4__outbound_quotas.sql");
      jdbc.update("UPDATE astra_schema_version SET version=4 WHERE version=3");
      current = 4;
    }
    if (current == 4) {
      script("V5__passive_reply_contexts.sql");
      jdbc.update("UPDATE astra_schema_version SET version=5 WHERE version=4");
      current = 5;
    }
    if (current == 5) {
      script("V6__group_reply_policy.sql");
      transaction.executeWithoutResult(
          tx -> {
            // V5 group deadlines were 5 minutes after the original message time.
            jdbc.update(
                "UPDATE astra_reply_contexts SET expires_at=expires_at+3300000 WHERE maximum=5");
            jdbc.update("UPDATE astra_schema_version SET version=6 WHERE version=5");
          });
      current = 6;
    }
    if (current == 6) {
      script("V7__query_and_cleanup_indexes.sql");
      jdbc.update("UPDATE astra_schema_version SET version=7 WHERE version=6");
      current = 7;
    }
    if (current == 7) {
      script("V8__quota_cleanup_indexes.sql");
      jdbc.update("UPDATE astra_schema_version SET version=8 WHERE version=7");
      current = 8;
    }
    if (current == 8) {
      script("V9__rejected_replies.sql");
      jdbc.update("UPDATE astra_schema_version SET version=9 WHERE version=8");
    }
  }

  int deleteInBatches(String table, String key, String filter, long cutoff, String dependentTable) {
    int total = 0;
    while (!Thread.currentThread().isInterrupted()) {
      int count = deleteBatch(table, key, filter, cutoff, dependentTable);
      total += count;
      if (count < CLEANUP_BATCH_SIZE) break;
    }
    return total;
  }

  int deleteBatch(String table, String key, String filter, long cutoff, String dependentTable) {
    return transaction.execute(
        tx -> {
          // Lock the selected rows on servers with concurrent writers until both deletes commit.
          String locking = dialect.equals("sqlite") ? "" : " FOR UPDATE";
          var keys =
              jdbc.queryForList(
                  "SELECT " + key + " FROM " + table + " WHERE " + filter + " LIMIT "
                      + CLEANUP_BATCH_SIZE + locking,
                  String.class,
                  cutoff);
          if (keys.isEmpty()) return 0;
          String byKey = " WHERE " + key + " IN (" + placeholders(keys.size()) + ")";
          Object[] args = keys.toArray();
          if (dependentTable != null) jdbc.update("DELETE FROM " + dependentTable + byKey, args);
          return jdbc.update("DELETE FROM " + table + byKey, args);
        });
  }

  static String placeholders(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  private static void addMysqlPropertyIfAbsent(
      HikariConfig config, String url, String key, String value) {
    if (url == null || !url.contains(key + "=")) config.addDataSourceProperty(key, value);
  }

  private void script(String name) {
    try (InputStream in = getClass().getResourceAsStream("/db/" + dialect + "/" + name)) {
      if (in == null) throw new IllegalStateException("Schema not found");
      for (String sql : new String(in.readAllBytes(), StandardCharsets.UTF_8).split(";"))
        if (!sql.isBlank()) {
          var alter =
              java.util.regex.Pattern.compile("(?is)^\\s*ALTER TABLE (\\w+) ADD COLUMN (\\w+).*?")
                  .matcher(sql);
          if (alter.matches() && columnExists(alter.group(1), alter.group(2))) continue;
          var createIndex =
              java.util.regex.Pattern.compile(
                      "(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)\\s+ON\\s+(\\w+).*?")
                  .matcher(sql);
          if (createIndex.matches() && indexExists(createIndex.group(2), createIndex.group(1)))
            continue;
          var alterIndex =
              java.util.regex.Pattern.compile(
                      "(?is)^\\s*ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+(?:UNIQUE\\s+)?INDEX\\s+(\\w+).*?")
                  .matcher(sql);
          if (alterIndex.matches() && indexExists(alterIndex.group(1), alterIndex.group(2)))
            continue;
          jdbc.execute(sql);
        }
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private boolean columnExists(String table, String column) {
    try (var connection = source.getConnection();
        var fields =
            connection.getMetaData().getColumns(connection.getCatalog(), null, table, column)) {
      return fields.next();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private boolean indexExists(String table, String index) {
    try (var connection = source.getConnection();
        var indexes =
            connection
                .getMetaData()
                .getIndexInfo(connection.getCatalog(), null, table, false, false)) {
      while (indexes.next()) {
        String existing = indexes.getString("INDEX_NAME");
        if (existing != null && existing.equalsIgnoreCase(index)) return true;
      }
      return false;
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public void close() {
    source.close();
  }
}
