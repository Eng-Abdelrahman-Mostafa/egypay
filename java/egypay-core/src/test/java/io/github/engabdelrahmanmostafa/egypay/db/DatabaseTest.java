package io.github.engabdelrahmanmostafa.egypay.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Failure;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.migrations.Blueprint;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases.FreshDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The database layer on every configured engine. */
class DatabaseTest {
  private static FreshDatabase probe(Engine engine) {
    FreshDatabase fresh = TestDatabases.fresh(engine);
    Blueprint b = new Blueprint(engine);
    b.id();
    b.bigInteger("n").nullable();
    b.timestamp("at").nullable();
    b.flag("on", false);
    b.string("label").nullable();
    b.unique("probe_n_unique", "n");
    for (String sql : b.createSql("probe")) {
      fresh.database().execute(sql);
    }
    return fresh;
  }

  private static Map<String, Object> row(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void timestampsAreUtcWallClockTextAndRoundTrip(Engine engine) {
    assumeTrue(TestDatabases.configured(engine));
    // The surefire run sets the JVM zone to Africa/Cairo: nothing may shift by it.
    assertEquals("Africa/Cairo", TimeZone.getDefault().getID());
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      Instant at = Instant.parse("2026-07-01T23:30:15Z");
      long big = 9007199254740993L;
      db.insert("probe", row("n", big, "at", at, "on", true, "label", "x"));
      Row r = db.table("probe").first();
      assertEquals(at, r.instant("at"));
      assertTrue(r.text("at").startsWith("2026-07-01 23:30:15"), r.text("at"));
      assertEquals(big, r.longValue("n"));
      assertTrue(r.bool("on"));
      assertEquals(1, db.table("probe").where("at", "<", at.plusSeconds(1)).count());
      assertEquals(0, db.table("probe").where("at", "<", at).count());
      assertEquals(1, db.table("probe").where("on", true).count());
      assertEquals(Engine.valueOf(engine.name()), db.engine());
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void insertOrIgnoreAndInsertGetId(Engine engine) {
    assumeTrue(TestDatabases.configured(engine));
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      long a = db.insertGetId("probe", row("n", 1L));
      long b = db.insertGetId("probe", row("n", 2L));
      assertTrue(b > a);
      assertEquals(0, db.insertOrIgnore("probe", row("n", 1L)));
      assertEquals(1, db.insertOrIgnore("probe", row("n", 3L)));
      // Inside a transaction too (a unique violation must not abort it on PostgreSQL).
      db.run(
          () -> {
            assertEquals(0, db.insertOrIgnore("probe", row("n", 3L)));
            assertEquals(1, db.insertOrIgnore("probe", row("n", 4L)));
          });
      assertEquals(4, db.table("probe").count());
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void nestedTransactionsAreSavepointsAndHooksRunAfterCommit(Engine engine) {
    assumeTrue(TestDatabases.configured(engine));
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      List<String> log = new ArrayList<>();
      db.run(
          () -> {
            assertTrue(db.inTransaction());
            assertTrue(Transactions.inTransaction());
            db.insert("probe", row("n", 1L));
            db.afterCommit(() -> log.add("hook in tx=" + Transactions.inTransaction()));
            assertThrows(
                EgypayException.class,
                () ->
                    db.run(
                        () -> {
                          db.insert("probe", row("n", 2L));
                          throw new IllegalStateException("inner fails");
                        }));
            db.run(() -> db.insert("probe", row("n", 3L)));
            assertTrue(log.isEmpty());
          });
      assertEquals(List.of("hook in tx=false"), log);
      assertFalse(db.inTransaction());
      List<Long> ns = new ArrayList<>();
      for (Row r : db.table("probe").orderBy("n").get()) {
        ns.add(r.longValue("n"));
      }
      assertEquals(List.of(1L, 3L), ns);

      // A rolled back transaction drops its rows and its hooks.
      assertThrows(
          EgypayException.class,
          () ->
              db.run(
                  () -> {
                    db.insert("probe", row("n", 9L));
                    db.afterCommit(() -> log.add("never"));
                    throw new IllegalStateException("outer fails");
                  }));
      assertEquals(0, db.table("probe").where("n", 9L).count());
      assertEquals(1, log.size());

      // Outside a transaction a hook runs at once.
      db.afterCommit(() -> log.add("now"));
      assertEquals("now", log.get(1));
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void withinTransactionJoinsTheApplicationsTransaction(Engine engine) throws SQLException {
    assumeTrue(TestDatabases.configured(engine));
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      List<String> log = new ArrayList<>();
      try (Connection app = fresh.dataSource().getConnection()) {
        app.setAutoCommit(false);
        db.withinTransaction(
            app,
            () -> {
              assertTrue(Transactions.inTransaction());
              db.insert("probe", row("n", 5L));
              db.run(() -> db.insert("probe", row("n", 6L)));
              db.afterCommit(() -> log.add("delivered"));
              return null;
            });
        assertTrue(log.isEmpty());
        app.commit();
        db.committed(app);
        assertEquals(List.of("delivered"), log);
        app.setAutoCommit(true);
      }
      assertEquals(2, db.table("probe").count());
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void concurrentWritersSerializeOnALockedRow(Engine engine) throws Exception {
    assumeTrue(TestDatabases.configured(engine));
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      long id = db.insertGetId("probe", row("n", 0L));
      int threads = 4;
      int each = 10;
      java.util.concurrent.ExecutorService pool =
          java.util.concurrent.Executors.newFixedThreadPool(threads);
      try {
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          futures.add(
              pool.submit(
                  () -> {
                    for (int i = 0; i < each; i++) {
                      db.run(
                          () -> {
                            Row r = db.table("probe").where("id", id).lockForUpdate().first();
                            db.table("probe")
                                .where("id", id)
                                .update(row("n", r.longValue("n") + 1));
                          });
                    }
                  }));
        }
        for (java.util.concurrent.Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdown();
      }
      assertEquals((long) threads * each, db.table("probe").where("id", id).first().longValue("n"));
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void jsonValuesFitJsonAndTextColumns(Engine engine) {
    assumeTrue(TestDatabases.configured(engine));
    try (FreshDatabase fresh = probe(engine)) {
      Database db = fresh.database();
      io.github.engabdelrahmanmostafa.egypay.migrations.Migrations.migrate(
          db,
          io.github.engabdelrahmanmostafa.egypay.migrations.Migrations.settingsTableMigrations());
      io.github.engabdelrahmanmostafa.egypay.json.Json payload =
          io.github.engabdelrahmanmostafa.egypay.json.Json.obj("enabled", true, "n", 2);
      db.insert(
          "settings", row("group", "egypay", "name", "x", "locked", false, "payload", payload));
      db.insert("probe", row("n", 1L, "label", payload));
      assertEquals(
          payload,
          io.github.engabdelrahmanmostafa.egypay.json.JsonCodec.decode(
              db.table("settings").first().text("payload")));
      assertEquals("{\"enabled\":true,\"n\":2}", db.table("probe").first().text("label"));
    }
  }

  @Test
  void failuresAreClassified() {
    assertEquals(Failure.DEADLOCK, Database.failureOf(new SQLException("x", "40P01")));
    assertEquals(Failure.DEADLOCK, Database.failureOf(new SQLException("x", "40001", 1213)));
    assertEquals(Failure.LOCK_TIMEOUT, Database.failureOf(new SQLException("x", "HY000", 1205)));
    assertEquals(Failure.LOCK_TIMEOUT, Database.failureOf(new SQLException("x", "55P03")));
    assertEquals(
        Failure.LOCK_TIMEOUT,
        Database.failureOf(new SQLException("[SQLITE_BUSY] The database file is locked", null, 5)));
    assertEquals(
        Failure.LOST_CONNECTION,
        Database.failureOf(new RuntimeException(new SQLException("gone", "08006"))));
    assertEquals(Failure.NONE, Database.failureOf(new SQLException("dup", "23505")));
    assertTrue(Database.wrap(new SQLException("x", "40P01")).retryable());
    assertFalse(Database.wrap(new SQLException("dup", "23505")).retryable());
    assertEquals(EgypayException.Code.DATABASE, Database.wrap(new SQLException("x")).code());
  }

  @Test
  void cancelledTransactionsRunAgain() {
    try (FreshDatabase fresh = probe(Engine.SQLITE)) {
      Database db = fresh.database();
      AtomicInteger calls = new AtomicInteger();
      long before = Database.transactionRetries();
      String result =
          db.transaction(
              () -> {
                db.insert("probe", row("n", (long) calls.get() + 100));
                if (calls.incrementAndGet() < 3) {
                  throw new SQLException("deadlock", "40P01");
                }
                return "done";
              });
      assertEquals("done", result);
      assertEquals(3, calls.get());
      assertEquals(before + 2, Database.transactionRetries());
      // Only the last attempt's row was committed.
      assertEquals(1, db.table("probe").count());
      // A failure that is not a cancellation does not run again.
      AtomicInteger once = new AtomicInteger();
      assertThrows(
          EgypayException.class,
          () ->
              db.run(
                  () -> {
                    once.incrementAndGet();
                    throw new SQLException("dup", "23505");
                  }));
      assertEquals(1, once.get());
    }
  }

  @Test
  void inMemorySqliteSharesOneConnection() {
    Database db = Database.fromUrl("jdbc:sqlite::memory:");
    assertEquals(Engine.SQLITE, db.engine());
    db.execute("create table t (n integer)");
    db.run(() -> db.execute("insert into t (n) values (?)", 1L));
    assertEquals(1L, db.first("select count(*) as c from t").longValue("c"));
    assertNull(db.first("select * from t where n = ?", 2L));
  }

  @Test
  void conversionsAreTolerant() {
    assertEquals(5L, Database.toLong(new java.math.BigInteger("5")));
    assertEquals(7L, Database.toLong("7"));
    assertNull(Database.toLongOrNull(null));
    assertTrue(Database.toBool("1"));
    assertFalse(Database.toBool("false"));
    assertEquals(
        Instant.parse("2026-01-02T03:04:05.123Z"),
        Database.toInstant("2026-01-02 03:04:05.123456"));
    assertEquals(
        "2026-01-02 03:04:05", Database.timestampText(Instant.parse("2026-01-02T03:04:05.9Z")));
  }
}
