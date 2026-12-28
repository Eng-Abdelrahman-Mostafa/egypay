package io.github.engabdelrahmanmostafa.egypay.migrations;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * egypay's tables and the runner that records them in Laravel's {@code migrations} table ({@code
 * id}, {@code migration}, {@code batch}), so a database migrated by Laravel or another egypay port
 * is recognised as up to date.
 *
 * <p>The migration names and the resulting tables, columns and indexes are the same as every other
 * egypay implementation's (spec/schema.yaml and the db.schema vectors), so applications in
 * different languages can share one database. Applications that manage their schema with Flyway or
 * Liquibase can run these sets from a Java migration (call {@link #migrate} with the same
 * DataSource), or export the DDL with {@link Blueprint}.
 */
public final class Migrations {
  private Migrations() {}

  /** The table that records which migrations have run. */
  public static final String MIGRATIONS_TABLE = "migrations";

  /** The PostgreSQL advisory lock migrations hold: {@code laravel} in ASCII. */
  private static final String PG_LOCK = "30506441374066028";

  private static final String MYSQL_LOCK = "left(concat('laravel_migrations:', database()), 64)";

  private static final List<String> TIMESTAMPS_7 =
      List.of(
          "authorized_at",
          "paid_at",
          "failed_at",
          "refunded_at",
          "voided_at",
          "expired_at",
          "cancelled_at");

  private static final List<String> LEGACY_TABLES =
      List.of("payment_transactions", "payment_refunds", "payment_webhook_receipts");

  // ------------------------------------------------------------------------------------------
  // The sets

  private static void exec(Database db, List<String> statements) {
    for (String sql : statements) {
      db.execute(sql);
    }
  }

  private static Migration create(String name, String table, Consumer<Blueprint> define) {
    return Migration.of(
        name,
        (db, ctx) -> {
          Blueprint t = new Blueprint(ctx.engine());
          define.accept(t);
          exec(db, t.createSql(table));
        });
  }

  private static void alter(
      Database db, MigrationContext ctx, String table, Consumer<Blueprint> define) {
    Blueprint t = new Blueprint(ctx.engine());
    define.accept(t);
    exec(db, t.alterSql(table));
  }

  private static final List<Migration> ALL =
      List.of(
          create(
              "2026_01_01_000001_create_payment_transactions_table",
              "payment_transactions",
              t -> {
                t.id();
                t.string("tenant_key", 64).defaultText("");
                t.string("provider", 64);
                t.string("driver", 64);
                t.string("reference", 64);
                t.string("provider_reference").nullable();
                t.string("transaction_id").nullable();
                t.string("idempotency_key").nullable();
                t.string("fingerprint", 64).nullable();
                t.bigInteger("amount_minor");
                t.bigInteger("refunded_minor").defaultNumber(0);
                t.string("currency", 3);
                t.string("status", 32);
                t.string("raw_status").nullable();
                t.string("method").nullable();
                t.string("description").nullable();
                t.text("action").nullable();
                t.text("customer").nullable();
                t.text("metadata").nullable();
                t.text("raw_request").nullable();
                t.text("raw_response").nullable();
                t.text("last_error").nullable();
                for (String c : TIMESTAMPS_7) {
                  t.timestamp(c).nullable();
                }
                t.timestamps();
                t.unique("payment_tx_tenant_reference_unique", "tenant_key", "reference");
                t.unique("payment_tx_tenant_idempotency_unique", "tenant_key", "idempotency_key");
                t.index(
                    "payment_tx_tenant_provider_ref_index",
                    "tenant_key",
                    "provider",
                    "provider_reference");
                t.index(
                    "payment_tx_tenant_provider_txn_index",
                    "tenant_key",
                    "provider",
                    "transaction_id");
                t.index("payment_tx_status_created_index", "status", "created_at");
              }),
          create(
              "2026_01_01_000002_create_payment_transaction_events_table",
              "payment_transaction_events",
              t -> {
                t.id();
                t.bigInteger("payment_transaction_id");
                t.string("from_status", 32).nullable();
                t.string("to_status", 32);
                t.string("source", 32);
                t.string("raw_status").nullable();
                t.text("note").nullable();
                t.text("payload").nullable();
                t.timestamp("created_at").nullable();
                t.index("payment_tx_events_tx_index", "payment_transaction_id");
              }),
          create(
              "2026_01_01_000003_create_payment_refunds_table",
              "payment_refunds",
              t -> {
                t.id();
                t.bigInteger("payment_transaction_id");
                t.string("tenant_key", 64).defaultText("");
                t.string("refund_reference", 64);
                t.string("idempotency_key").nullable();
                t.bigInteger("amount_minor");
                t.string("currency", 3);
                t.string("status", 32);
                t.string("reason").nullable();
                t.string("provider_id").nullable();
                t.text("raw").nullable();
                t.text("last_error").nullable();
                t.timestamps();
                t.index("payment_refunds_tx_index", "payment_transaction_id");
                t.unique(
                    "payment_refunds_tenant_reference_unique", "tenant_key", "refund_reference");
                t.unique(
                    "payment_refunds_tx_idempotency_unique",
                    "payment_transaction_id",
                    "idempotency_key");
              }),
          create(
              "2026_01_01_000004_create_payment_webhook_receipts_table",
              "payment_webhook_receipts",
              t -> {
                t.id();
                t.string("tenant_key", 64).defaultText("");
                t.string("provider", 64);
                t.string("event_key", 191);
                t.string("status", 32);
                t.string("reference").nullable();
                t.integer("attempts").defaultNumber(0);
                t.text("event");
                t.text("last_error").nullable();
                t.timestamp("processed_at").nullable();
                t.timestamps();
                t.unique(
                    "payment_webhooks_provider_tenant_event_unique",
                    "provider",
                    "tenant_key",
                    "event_key");
                t.index("payment_webhooks_status_updated_index", "status", "updated_at");
              }),
          Migration.of(
              "2026_12_18_000001_rename_tenant_key_to_tenant_id", Migrations::renameTenantKey),
          Migration.of(
              "2026_12_18_000002_add_routing_columns_to_payment_tables",
              Migrations::addRoutingColumns),
          create(
              "2026_12_18_000003_create_payment_intents_table",
              "payment_intents",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("reference", 64);
                t.string("idempotency_key").nullable();
                t.string("fingerprint", 64).nullable();
                t.bigInteger("amount_minor");
                t.string("currency", 3);
                t.string("status", 32);
                t.string("description").nullable();
                t.text("customer").nullable();
                t.text("items").nullable();
                t.text("metadata").nullable();
                t.text("options").nullable();
                t.string("beneficiary_id", 64).defaultText("");
                t.bigInteger("paid_transaction_id").nullable();
                t.timestamp("paid_at").nullable();
                t.timestamps();
                t.unique("payment_intents_tenant_reference_unique", "tenant_id", "reference");
                t.unique(
                    "payment_intents_tenant_idempotency_unique", "tenant_id", "idempotency_key");
              }),
          create(
              "2026_12_18_000004_create_payment_outbox_table",
              "payment_outbox",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.bigInteger("payment_transaction_id");
                t.string("kind", 32);
                t.string("dedupe_key", 191);
                t.text("payload");
                t.string("status", 16);
                t.integer("attempts").defaultNumber(0);
                t.text("last_error").nullable();
                t.timestamp("claimed_at").nullable();
                t.timestamp("delivered_at").nullable();
                t.timestamps();
                t.unique("payment_outbox_tenant_dedupe_unique", "tenant_id", "dedupe_key");
                t.index("payment_outbox_status_updated_index", "status", "updated_at");
              }),
          create(
              "2026_12_18_000005_create_payment_saved_cards_table",
              "payment_saved_cards",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("provider", 64);
                t.string("customer", 191);
                t.string("reference", 64);
                t.string("status", 16);
                t.text("token").nullable();
                t.string("token_hash", 64).nullable();
                t.string("last_four", 4).nullable();
                t.string("brand", 32).nullable();
                t.integer("expiry_month").nullable();
                t.integer("expiry_year").nullable();
                t.flag("is_default", false);
                t.timestamps();
                t.unique("payment_cards_tenant_reference_unique", "tenant_id", "reference");
                t.index("payment_cards_tenant_customer_index", "tenant_id", "provider", "customer");
                t.index("payment_cards_tenant_token_index", "tenant_id", "provider", "token_hash");
              }),
          create(
              "2026_12_18_000006_create_payment_payouts_table",
              "payment_payouts",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("provider", 64);
                t.string("reference", 64);
                t.string("idempotency_key", 191);
                t.bigInteger("amount_minor");
                t.string("currency", 3);
                t.string("method", 32);
                t.text("destination");
                t.string("destination_hint", 64).nullable();
                t.string("status", 16);
                t.string("provider_reference").nullable();
                t.text("raw").nullable();
                t.text("last_error").nullable();
                t.timestamp("completed_at").nullable();
                t.timestamps();
                t.unique("payment_payouts_tenant_reference_unique", "tenant_id", "reference");
                t.unique(
                    "payment_payouts_tenant_idempotency_unique", "tenant_id", "idempotency_key");
                t.index("payment_payouts_status_updated_index", "status", "updated_at");
              }),
          Migration.of(
              "2026_12_19_000001_add_multi_currency_columns", Migrations::addMultiCurrencyColumns),
          create(
              "2026_12_19_000002_create_payment_fx_quotes_table",
              "payment_fx_quotes",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("reference", 32);
                t.bigInteger("intent_id");
                t.integer("generation").defaultNumber(1);
                t.bigInteger("base_minor");
                t.string("base_currency", 3);
                t.string("presentment_currency", 3);
                t.string("rate", 64);
                t.string("per", 64);
                t.string("rate_date", 10).nullable();
                t.string("rate_provider", 64);
                t.string("rounding", 16);
                t.integer("markup_bps").defaultNumber(0);
                t.timestamp("expires_at");
                t.timestamps();
                t.unique("payment_fx_quotes_tenant_reference_unique", "tenant_id", "reference");
                t.unique(
                    "payment_fx_quotes_intent_currency_unique",
                    "tenant_id",
                    "intent_id",
                    "presentment_currency",
                    "generation");
              }),
          create(
              "2026_12_19_000003_create_payment_provider_customers_table",
              "payment_provider_customers",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("provider", 64);
                t.string("customer", 191);
                t.string("provider_customer_id", 191);
                t.timestamps();
                t.unique("payment_provider_customers_unique", "tenant_id", "provider", "customer");
              }),
          create(
              "2026_12_19_000004_create_payment_routing_rules_table",
              "payment_routing_rules",
              t -> {
                t.id();
                t.string("tenant_id", 64).defaultText("");
                t.string("rule_id", 64);
                t.integer("position").defaultNumber(0);
                t.bigInteger("priority").defaultNumber(0);
                t.flag("enabled", true);
                t.flag("locked", false);
                t.text("body");
                t.integer("version").defaultNumber(1);
                t.string("updated_by", 191).nullable();
                t.timestamps();
                t.unique("payment_routing_rules_tenant_rule_unique", "tenant_id", "rule_id");
                t.index("payment_routing_rules_tenant_enabled_index", "tenant_id", "enabled");
              }));

  /** Every payment table's migrations, in order. */
  public static List<Migration> allMigrations() {
    return new ArrayList<>(ALL);
  }

  /** The central database's migrations: every payment table. */
  public static List<Migration> centralMigrations() {
    return allMigrations();
  }

  /**
   * Each tenant database's migrations (database-per-tenant isolation): the same set as the central
   * one. Run it with the {@code tenant} option so the rows already there become the tenant's.
   */
  public static List<Migration> tenantMigrations() {
    return allMigrations();
  }

  /** The spatie/laravel-settings {@code settings} table, for the settings reader. */
  public static List<Migration> settingsTableMigrations() {
    return List.of(
        create(
            "2019_12_31_000001_create_settings_table",
            "settings",
            t -> {
              t.id();
              t.string("group");
              t.string("name");
              t.flag("locked", false);
              t.json("payload");
              t.timestamps();
              t.unique("settings_group_name_unique", "group", "name");
            }));
  }

  private static void renameTenantKey(Database db, MigrationContext ctx) {
    for (String name : LEGACY_TABLES) {
      alter(db, ctx, name, t -> t.renameColumn("tenant_key", "tenant_id"));
    }
    if (ctx.tenant() != null && !ctx.tenant().isEmpty()) {
      for (String name : LEGACY_TABLES) {
        String col = Database.quote(ctx.engine(), "tenant_id");
        db.execute(
            "update "
                + Database.quote(ctx.engine(), name)
                + " set "
                + col
                + " = ? where "
                + col
                + " = ?",
            ctx.tenant(),
            "");
      }
    }
  }

  private static void addRoutingColumns(Database db, MigrationContext ctx) {
    alter(
        db,
        ctx,
        "payment_transactions",
        t -> {
          t.bigInteger("intent_id").nullable();
          t.string("collector", 16).defaultText("");
          t.string("beneficiary_id", 64).defaultText("");
          t.string("mirror_of", 64).nullable();
          t.flag("needs_review", false);
          t.text("review_reason").nullable();
          t.bigInteger("paid_minor").nullable();
          t.index("payment_tx_tenant_intent_index", "tenant_id", "intent_id");
          t.index("payment_tx_beneficiary_index", "beneficiary_id");
        });
    alter(db, ctx, "payment_transaction_events", t -> t.string("tenant_id", 64).defaultText(""));
    db.execute(
        "UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM "
            + "payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')");
    alter(
        db,
        ctx,
        "payment_webhook_receipts",
        t -> {
          t.timestamp("claimed_at").nullable();
          t.string("format", 64).nullable();
        });
  }

  private static void addMultiCurrencyColumns(Database db, MigrationContext ctx) {
    alter(
        db,
        ctx,
        "payment_intents",
        t -> {
          t.text("routing_decision").nullable();
          t.string("rules_hash", 64).nullable();
          t.string("country", 2).nullable();
          t.text("context").nullable();
        });
    alter(
        db,
        ctx,
        "payment_transactions",
        t -> {
          t.bigInteger("fx_quote_id").nullable();
          t.bigInteger("base_amount_minor").nullable();
          t.string("base_currency", 3).nullable();
          t.string("routing_rule", 64).nullable();
          t.bigInteger("settled_minor").nullable();
          t.string("settled_currency", 3).nullable();
          t.string("payer_country", 2).nullable();
          t.bigInteger("customer_paid_minor").nullable();
          t.string("customer_paid_currency", 3).nullable();
          t.timestamp("completion_requested_at").nullable();
        });
    alter(db, ctx, "payment_refunds", t -> t.bigInteger("base_amount_minor").nullable());
    alter(
        db,
        ctx,
        "payment_saved_cards",
        t -> {
          t.string("provider_customer", 191).nullable();
          t.string("kind", 16).defaultText("card");
        });
  }

  // ------------------------------------------------------------------------------------------
  // The runner

  private static String hasTableSql(Engine engine) {
    return switch (engine) {
      case POSTGRES ->
          "select count(*) as n from information_schema.tables where table_schema = current_schema() and table_name = ? and table_type = 'BASE TABLE'";
      case MYSQL ->
          "select count(*) as n from information_schema.tables where table_schema = database() and table_name = ? and table_type = 'BASE TABLE'";
      case SQLITE -> "select count(*) as n from sqlite_master where type = 'table' and name = ?";
    };
  }

  /** Whether db has a table named table. */
  public static boolean hasTable(Database db, String table) {
    Row row = db.first(hasTableSql(db.engine()), table);
    return row != null && row.longValue("n") > 0;
  }

  private static List<Migration> sorted(List<Migration> list) {
    Set<String> seen = new HashSet<>();
    for (Migration m : list) {
      if (m.name() == null || m.name().isEmpty()) {
        throw new IllegalArgumentException("a migration has no name");
      }
      if (!seen.add(m.name())) {
        throw new IllegalArgumentException("two migrations are named `" + m.name() + "`");
      }
    }
    List<Migration> out = new ArrayList<>(list);
    // Byte order (names are ASCII).
    out.sort((a, b) -> a.name().compareTo(b.name()));
    return out;
  }

  /** Creates the migrations table, with Laravel's columns, when it doesn't exist. */
  private static void createTable(Database db) {
    db.run(
        () -> {
          if (hasTable(db, MIGRATIONS_TABLE)) {
            return;
          }
          Blueprint t = new Blueprint(db.engine());
          t.increments("id");
          t.string("migration");
          t.integer("batch");
          exec(db, t.createSql(MIGRATIONS_TABLE));
        });
  }

  /** The migrations the database has run: name to batch. */
  private static Map<String, Long> ran(Database db) {
    Map<String, Long> out = new LinkedHashMap<>();
    for (Row row : db.table(MIGRATIONS_TABLE).orderBy("id").get()) {
      out.put(row.text("migration"), row.longValue("batch"));
    }
    return out;
  }

  /** A held migration lock. */
  private interface Lock extends AutoCloseable {
    @Override
    void close();
  }

  /**
   * Takes the migration lock so concurrent deployments don't run one migration twice: an advisory
   * lock on PostgreSQL and a named lock on MySQL, each held on a connection of its own (the data
   * source needs two or more connections). SQLite's write lock is taken per migration instead.
   */
  private static Lock lock(Database db) {
    if (db.engine() == Engine.SQLITE) {
      return () -> {};
    }
    Connection holder;
    try {
      holder = db.dataSource().getConnection();
    } catch (SQLException e) {
      throw Database.wrap(e);
    }
    try {
      if (db.engine() == Engine.POSTGRES) {
        holder.setAutoCommit(false);
        try (Statement s = holder.createStatement()) {
          s.execute(
              "select 1 from set_config('idle_in_transaction_session_timeout', '0', true), pg_advisory_xact_lock("
                  + PG_LOCK
                  + ")");
        }
        return () -> {
          try (holder) {
            holder.rollback();
          } catch (SQLException e) {
            // closing ends the transaction and its lock
          }
        };
      }
      try (Statement s = holder.createStatement();
          ResultSet rs = s.executeQuery("select get_lock(" + MYSQL_LOCK + ", 86400) as acquired")) {
        if (!rs.next() || rs.getLong(1) != 1) {
          throw EgypayException.framework("another migrate held the migration lock for a day");
        }
      }
      return () -> {
        try (holder;
            Statement s = holder.createStatement()) {
          s.execute("select release_lock(" + MYSQL_LOCK + ")");
        } catch (SQLException e) {
          // closing the session releases its locks
        }
      };
    } catch (SQLException | RuntimeException e) {
      try {
        holder.close();
      } catch (SQLException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e instanceof SQLException s ? Database.wrap(s) : (RuntimeException) e;
    }
  }

  /** {@link #migrate(Database, List, MigrateOptions)} with the default options. */
  public static int migrate(Database db, List<Migration> list) {
    return migrate(db, list, MigrateOptions.defaults());
  }

  /**
   * Run every pending migration of list in ascending name order; how many ran. The migrations of
   * one call share one batch number; each runs in a transaction that also records it (MySQL commits
   * DDL implicitly, so a failing migration there can leave earlier statements applied). A failure
   * stops the run, keeping the migrations before it.
   */
  public static int migrate(Database db, List<Migration> list, MigrateOptions options) {
    List<Migration> ordered = sorted(list);
    try (Lock held = lock(db)) {
      createTable(db);
      Map<String, Long> done = ran(db);
      long batch = 1;
      for (long b : done.values()) {
        batch = Math.max(batch, b + 1);
      }
      MigrationContext ctx = new MigrationContext(db.engine(), options.tenant());
      int count = 0;
      for (Migration migration : ordered) {
        if (done.containsKey(migration.name())) {
          continue;
        }
        if (options.starting() != null) {
          options.starting().accept(migration.name());
        }
        long thisBatch = batch;
        boolean applied;
        try {
          applied =
              db.transaction(
                  () -> {
                    // Read again under the transaction: on SQLite its write lock is what keeps two
                    // processes from running one migration.
                    Row exists =
                        db.table(MIGRATIONS_TABLE).where("migration", migration.name()).first("id");
                    if (exists != null) {
                      return false;
                    }
                    migration.run(db, ctx);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("migration", migration.name());
                    row.put("batch", thisBatch);
                    db.insert(MIGRATIONS_TABLE, row);
                    return true;
                  });
        } catch (RuntimeException e) {
          throw EgypayException.framework(
              "migration `" + migration.name() + "` failed: " + e.getMessage(), e);
        }
        if (applied) {
          count++;
        }
      }
      return count;
    }
  }

  /** The names of list's migrations the database hasn't run yet, in the order they would run. */
  public static List<String> pendingMigrations(Database db, List<Migration> list) {
    List<Migration> ordered = sorted(list);
    Map<String, Long> done = hasTable(db, MIGRATIONS_TABLE) ? ran(db) : Map.of();
    List<String> out = new ArrayList<>();
    for (Migration m : ordered) {
      if (!done.containsKey(m.name())) {
        out.add(m.name());
      }
    }
    return out;
  }
}
