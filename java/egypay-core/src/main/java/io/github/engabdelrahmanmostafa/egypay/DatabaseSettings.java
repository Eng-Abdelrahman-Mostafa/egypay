package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Setting values in a spatie/laravel-settings table: one row per property ({@code group}, {@code
 * name}, {@code locked}, {@code payload}), payload holding the JSON-encoded value as spatie writes
 * it. Central values are the rows of the group in the central database. A tenant's values are, per
 * {@link TenantRows}, the rows of the group in its own database or the rows of group {@code
 * tenant:<id>:<group>} in the central table. A row's locked makes a central value final for
 * tenants.
 *
 * <p>An application migrated from PHP keeps using its table; a new one can create it with the
 * settings table migrations.
 */
public final class DatabaseSettings implements Provider {
  /** Where tenants' rows are. */
  public enum TenantRows {
    /**
     * TENANT_DATABASE when the tenant databases return one for the tenant, CENTRAL_TABLE otherwise.
     */
    AUTO,
    /** The settings table of the tenant's own database, under the plain group name. */
    TENANT_DATABASE,
    /** The central table, under the group name made from the tenant template. */
    CENTRAL_TABLE
  }

  private static final Pattern TABLE = Pattern.compile("^[A-Za-z0-9_.]+$");

  private String table = "settings";
  private Database conn;
  private TenantDatabases tenants;
  private TenantRows tenantRows = TenantRows.AUTO;
  private String tenantGroup = "tenant:{tenant}:{group}";

  /** Read another table (letters, digits, {@code _} and {@code .}). */
  public DatabaseSettings table(String name) {
    if (!TABLE.matcher(name).matches()) {
      throw new IllegalArgumentException("invalid settings table name `" + name + "`");
    }
    table = name;
    return this;
  }

  /** Read central rows (and central-table tenant rows) on conn instead of the caller's database. */
  public DatabaseSettings connection(Database database) {
    conn = database;
    return this;
  }

  /** Each tenant's own database (database-per-tenant isolation). */
  public DatabaseSettings tenantDatabases(TenantDatabases t) {
    tenants = t;
    return this;
  }

  /** Where tenants' rows are. */
  public DatabaseSettings tenantRows(TenantRows rows) {
    tenantRows = rows;
    return this;
  }

  /** The group name of a tenant's rows in the central table ({tenant} and {group} are replaced). */
  public DatabaseSettings tenantGroup(String template) {
    tenantGroup = template;
    return this;
  }

  private record Place(Database db, String group) {}

  private Place place(Ctx ctx, String owner, String group) {
    if (owner.equals(Tenancy.CENTRAL_OWNER)) {
      return new Place(central(ctx), group);
    }
    if (tenantRows != TenantRows.CENTRAL_TABLE && tenants != null) {
      Database d = tenants.tenantDatabase(ctx, owner);
      if (d != null) {
        return new Place(d, group);
      }
    }
    if (tenantRows == TenantRows.TENANT_DATABASE) {
      throw EgypayException.notFound("the database of tenant `" + owner + "`");
    }
    return new Place(
        central(ctx), tenantGroup.replace("{tenant}", owner).replace("{group}", group));
  }

  private Database central(Ctx ctx) {
    Database d = conn != null ? conn : ctx.db();
    if (d == null) {
      throw EgypayException.config("the settings table needs a database connection");
    }
    return d;
  }

  private static String payloadText(Database db) {
    return db.engine() == Database.Engine.MYSQL ? "CAST(payload AS CHAR)" : "CAST(payload AS TEXT)";
  }

  private static String jsonParam(Database db) {
    return db.engine() == Database.Engine.SQLITE ? "?" : "CAST(? AS JSON)";
  }

  @Override
  public Map<String, Value> load(Ctx ctx, String owner, String group) {
    Place p = place(ctx, owner, group);
    Database db = p.db();
    List<Row> rows;
    try {
      rows =
          db.select(
              "SELECT name, "
                  + payloadText(db)
                  + " AS payload, CASE WHEN locked THEN 1 ELSE 0 END AS locked FROM "
                  + db.quote(table)
                  + " WHERE "
                  + db.quote("group")
                  + " = ?",
              p.group());
    } catch (RuntimeException e) {
      throw Database.wrap(e);
    }
    Map<String, Value> out = new LinkedHashMap<>();
    for (Row row : rows) {
      String name = row.text("name");
      String payload = row.text("payload");
      Json value = Json.NULL;
      if (payload != null) {
        try {
          value = JsonCodec.decode(payload);
        } catch (RuntimeException e) {
          throw EgypayException.config(
              "settings row " + p.group() + "." + name + ": payload isn't JSON: " + e.getMessage());
        }
      }
      out.put(name, new Value(value, row.longValue("locked") != 0));
    }
    return out;
  }

  /** Store group.name for owner (insert or replace), as an admin screen would. */
  public void put(Ctx ctx, String owner, String group, String name, Json value, boolean locked) {
    Place p = place(ctx, owner, group);
    Database db = p.db();
    String payload = JsonCodec.encode(value);
    Object flag = db.value(locked);
    Object at = db.value(Instant.now());
    String g = db.quote("group");
    String t = db.quote(table);
    try {
      int changed =
          db.execute(
              "UPDATE "
                  + t
                  + " SET payload = "
                  + jsonParam(db)
                  + ", locked = ?, updated_at = ? WHERE "
                  + g
                  + " = ? AND name = ?",
              payload,
              flag,
              at,
              p.group(),
              name);
      if (changed > 0) {
        return;
      }
      // MySQL counts changed rows only: an unchanged value updates nothing but exists.
      if (!db.select(
              "SELECT 1 AS found FROM " + t + " WHERE " + g + " = ? AND name = ?", p.group(), name)
          .isEmpty()) {
        return;
      }
      db.execute(
          "INSERT INTO "
              + t
              + " ("
              + g
              + ", name, locked, payload, created_at, updated_at) VALUES (?, ?, ?, "
              + jsonParam(db)
              + ", ?, ?)",
          p.group(),
          name,
          flag,
          payload,
          at,
          at);
    } catch (RuntimeException e) {
      throw Database.wrap(e);
    }
  }

  /** Delete group.name of owner. */
  public void forget(Ctx ctx, String owner, String group, String name) {
    Place p = place(ctx, owner, group);
    Database db = p.db();
    try {
      db.execute(
          "DELETE FROM " + db.quote(table) + " WHERE " + db.quote("group") + " = ? AND name = ?",
          p.group(),
          name);
    } catch (RuntimeException e) {
      throw Database.wrap(e);
    }
  }
}
