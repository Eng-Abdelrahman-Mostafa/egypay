package io.github.engabdelrahmanmostafa.egypay.migrations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases.FreshDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The migrations on every configured engine: a fresh run and an upgrade of a 0.1 database (the four
 * original tables, with rows in them) both end at the golden db.schema snapshot, and the runner
 * records what it ran the way Laravel does.
 */
class MigrationsTest {
  /** The migrations egypay 0.1 shipped. */
  private static final List<String> MIGRATIONS_0_1 =
      List.of(
          "2026_01_01_000001_create_payment_transactions_table",
          "2026_01_01_000002_create_payment_transaction_events_table",
          "2026_01_01_000003_create_payment_refunds_table",
          "2026_01_01_000004_create_payment_webhook_receipts_table");

  private static final java.time.LocalDateTime NOW =
      java.time.LocalDateTime.parse("2026-01-01T00:00:00");

  private static Json golden(Engine engine) throws IOException {
    Json suite =
        JsonCodec.decode(
            Files.readAllBytes(
                Vectors.SPEC.resolve("vectors/egypay/schema/" + engine.wire() + ".json")));
    return ((Json.Obj) ((Json.Obj) suite).array("cases").get(0)).get("expected");
  }

  private static List<Migration> v01() {
    List<Migration> out = new ArrayList<>();
    for (Migration m : Migrations.allMigrations()) {
      if (MIGRATIONS_0_1.contains(m.name())) {
        out.add(m);
      }
    }
    return out;
  }

  private static List<String> names(List<Migration> list) {
    List<String> out = new ArrayList<>();
    for (Migration m : list) {
      out.add(m.name());
    }
    return out;
  }

  private static Map<String, Object> row(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static void insertPayment(Database db, String owner, String reference) {
    db.insert(
        "payment_transactions",
        row(
            "tenant_key",
            owner,
            "provider",
            "fake",
            "driver",
            "fake",
            "reference",
            reference,
            "amount_minor",
            25000L,
            "refunded_minor",
            0L,
            "currency",
            "EGP",
            "status",
            "pending",
            "metadata",
            "{}",
            "created_at",
            NOW,
            "updated_at",
            NOW));
    Row r = db.table("payment_transactions").where("reference", reference).first("id");
    db.insert(
        "payment_transaction_events",
        row(
            "payment_transaction_id",
            r.longValue("id"),
            "to_status",
            "pending",
            "source",
            "checkout",
            "created_at",
            NOW));
  }

  private static void seed01(Database db) {
    insertPayment(db, "", "pay_old_central");
    insertPayment(db, "7", "pay_old_tenant");
    db.insert(
        "payment_webhook_receipts",
        row(
            "tenant_key",
            "",
            "provider",
            "fake",
            "event_key",
            "evt_old",
            "status",
            "processed",
            "attempts",
            1L,
            "event",
            "{}",
            "created_at",
            NOW,
            "updated_at",
            NOW));
  }

  private static List<String> owners(Database db, String table) {
    List<String> out = new ArrayList<>();
    for (Row r : db.table(table).orderBy("id").get()) {
      out.add(r.text("tenant_id"));
    }
    return out;
  }

  private static Map<String, Long> batches(Database db) {
    Map<String, Long> out = new LinkedHashMap<>();
    for (Row r : db.table("migrations").orderBy("id").get()) {
      out.put(r.text("migration"), r.longValue("batch"));
    }
    return out;
  }

  private static void assertSchema(FreshDatabase fresh) throws IOException {
    Json actual = SchemaSnapshot.readSchema(fresh.database(), fresh.name());
    Json expected = golden(fresh.engine());
    assertEquals("", Vectors.diff(actual, expected));
  }

  @Test
  void centralAndTenantAreTheSameSetSettingsIsSeparate() {
    assertEquals(names(Migrations.centralMigrations()), names(Migrations.tenantMigrations()));
    assertEquals(14, Migrations.centralMigrations().size());
    assertEquals(
        List.of("2019_12_31_000001_create_settings_table"),
        names(Migrations.settingsTableMigrations()));
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void freshDatabaseMatchesTheGoldenSnapshotAndIsUpToDate(Engine engine) throws IOException {
    assumeTrue(TestDatabases.configured(engine), engine + " is not configured");
    try (FreshDatabase fresh = TestDatabases.fresh(engine)) {
      Database db = fresh.database();
      assertEquals(14, Migrations.pendingMigrations(db, Migrations.centralMigrations()).size());
      assertEquals(1, Migrations.migrate(db, Migrations.settingsTableMigrations()));
      assertEquals(14, Migrations.migrate(db, Migrations.centralMigrations()));
      assertSchema(fresh);
      assertEquals(List.of(), Migrations.pendingMigrations(db, Migrations.centralMigrations()));
      assertEquals(0, Migrations.migrate(db, Migrations.centralMigrations()));
      Map<String, Long> recorded = batches(db);
      assertEquals(1L, recorded.get("2019_12_31_000001_create_settings_table"));
      Set<Long> central = new HashSet<>();
      for (Migration m : Migrations.centralMigrations()) {
        central.add(recorded.get(m.name()));
      }
      assertEquals(Set.of(2L), central);
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void aV01DatabaseUpgradesToTheGoldenSnapshotWithItsRows(Engine engine) throws IOException {
    assumeTrue(TestDatabases.configured(engine), engine + " is not configured");
    try (FreshDatabase fresh = TestDatabases.fresh(engine)) {
      Database db = fresh.database();
      assertEquals(4, Migrations.migrate(db, v01()));
      seed01(db);
      assertEquals(10, Migrations.pendingMigrations(db, Migrations.centralMigrations()).size());
      assertEquals(1, Migrations.migrate(db, Migrations.settingsTableMigrations()));
      assertEquals(10, Migrations.migrate(db, Migrations.centralMigrations()));
      assertSchema(fresh);
      // The events took their payment's owner; central rows stay ''.
      assertEquals(List.of("", "7"), owners(db, "payment_transaction_events"));
      assertEquals(List.of("", "7"), owners(db, "payment_transactions"));
      Map<String, Long> recorded = batches(db);
      assertEquals(1L, recorded.get(MIGRATIONS_0_1.get(0)));
      assertEquals(2L, recorded.get("2019_12_31_000001_create_settings_table"));
      assertEquals(3L, recorded.get("2026_12_19_000004_create_payment_routing_rules_table"));
    }
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void aTenantsV01DatabaseGivesTheTenantItsUnownedRows(Engine engine) {
    assumeTrue(TestDatabases.configured(engine), engine + " is not configured");
    try (FreshDatabase fresh = TestDatabases.fresh(engine)) {
      Database db = fresh.database();
      Migrations.migrate(db, v01());
      seed01(db);
      Migrations.migrate(db, Migrations.tenantMigrations(), MigrateOptions.defaults().tenant("9"));
      assertEquals(List.of("9", "7"), owners(db, "payment_transactions"));
      assertEquals(List.of("9"), owners(db, "payment_webhook_receipts"));
      assertEquals(List.of("9", "7"), owners(db, "payment_transaction_events"));
    }
  }
}
