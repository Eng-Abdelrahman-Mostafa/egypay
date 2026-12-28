package io.github.engabdelrahmanmostafa.egypay.migrations;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads a database's tables, columns and indexes from the engine's catalogue, the way
 * spec/behaviour/persistence.md (Schema snapshots) describes, for the db.schema vectors.
 */
public final class SchemaSnapshot {
  private SchemaSnapshot() {}

  /** A query's rows as text cells, in the select list's order. */
  private static List<String[]> rows(Database db, String sql) {
    return db.withConnection(
        c -> {
          List<String[]> out = new ArrayList<>();
          try (PreparedStatement ps = c.prepareStatement(sql);
              ResultSet rs = ps.executeQuery()) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
              String[] cells = new String[n];
              for (int i = 0; i < n; i++) {
                cells[i] = rs.getString(i + 1);
              }
              out.add(cells);
            }
          }
          return out;
        });
  }

  private static String val(String s) {
    return s == null ? "" : s;
  }

  private static Json.Arr split(String s) {
    Json.Arr out = Json.arr();
    for (String p : s.split(",", -1)) {
      out.add(p);
    }
    return out;
  }

  /**
   * Migrates a fresh database of engine (the settings table, then the central set) and reads it.
   */
  public static Json.Obj snapshot(Engine engine) {
    try (TestDatabases.FreshDatabase fresh = TestDatabases.fresh(engine)) {
      for (List<Migration> list :
          List.of(Migrations.settingsTableMigrations(), Migrations.centralMigrations())) {
        Migrations.migrate(fresh.database(), list);
      }
      return readSchema(fresh.database(), fresh.name());
    }
  }

  /** Every table but {@code migrations}, by name, as {columns, indexes}. */
  public static Json.Obj readSchema(Database db, String database) {
    Engine engine = db.engine();
    String q =
        switch (engine) {
          case SQLITE ->
              "SELECT name AS c0 FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name";
          case POSTGRES ->
              "SELECT CAST(table_name AS TEXT) AS c0 FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name";
          case MYSQL ->
              "SELECT CAST(TABLE_NAME AS CHAR) AS c0 FROM information_schema.TABLES WHERE TABLE_SCHEMA = '"
                  + database
                  + "' ORDER BY TABLE_NAME";
        };
    Json.Obj out = Json.obj();
    for (String[] t : rows(db, q)) {
      String table = val(t[0]);
      if (table.equals("migrations")) {
        continue;
      }
      Json.Arr columns = Json.arr();
      Json.Arr indexes = Json.arr();
      switch (engine) {
        case SQLITE -> {
          for (String[] r :
              rows(
                  db,
                  "SELECT name AS c0, type AS c1, CAST(\"notnull\" AS TEXT) AS c2, dflt_value AS c3, CAST(pk AS TEXT) AS c4 FROM pragma_table_info('"
                      + table
                      + "') ORDER BY cid")) {
            columns.add(
                Json.obj(
                    "name",
                    r[0],
                    "type",
                    val(r[1]).toLowerCase(java.util.Locale.ROOT),
                    "nullable",
                    "0".equals(r[2]) && "0".equals(r[4]),
                    "default",
                    r[3],
                    "primary",
                    !"0".equals(r[4])));
          }
          for (String[] r :
              rows(
                  db,
                  "SELECT name AS c0, CAST(\"unique\" AS TEXT) AS c1, origin AS c2 FROM pragma_index_list('"
                      + table
                      + "') ORDER BY name")) {
            Json.Arr names = Json.arr();
            for (String[] c :
                rows(
                    db,
                    "SELECT name AS c0 FROM pragma_index_info('"
                        + val(r[0])
                        + "') ORDER BY seqno")) {
              if (c[0] != null) {
                names.add(c[0]);
              }
            }
            String name = "c".equals(r[2]) ? val(r[0]) : "(" + val(r[2]) + ")";
            indexes.add(Json.obj("name", name, "columns", names, "unique", "1".equals(r[1])));
          }
        }
        case POSTGRES -> {
          for (String[] r :
              rows(
                  db,
                  "SELECT CAST(column_name AS TEXT) AS c0, CAST(data_type AS TEXT) AS c1, CAST(character_maximum_length AS TEXT) AS c2, CAST(numeric_precision AS TEXT) AS c3, CAST(numeric_scale AS TEXT) AS c4, CAST(is_nullable AS TEXT) AS c5, CAST(column_default AS TEXT) AS c6 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '"
                      + table
                      + "' ORDER BY ordinal_position")) {
            String kind = val(r[1]);
            if (r[2] != null) {
              kind = kind + "(" + r[2] + ")";
            } else if (kind.equals("numeric") && r[3] != null && r[4] != null) {
              kind = "numeric(" + r[3] + "," + r[4] + ")";
            }
            columns.add(
                Json.obj(
                    "name", r[0], "type", kind, "nullable", "YES".equals(r[5]), "default", r[6]));
          }
          for (String[] r :
              rows(
                  db,
                  "SELECT CAST(i.relname AS TEXT) AS c0, CAST(ix.indisunique AS TEXT) AS c1, CAST(ix.indisprimary AS TEXT) AS c2, array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') AS c3 FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '"
                      + table
                      + "' ORDER BY i.relname")) {
            indexes.add(
                Json.obj(
                    "name", "true".equals(r[2]) ? "(primary)" : r[0],
                    "columns", split(val(r[3])),
                    "unique", "true".equals(r[1])));
          }
        }
        case MYSQL -> {
          for (String[] r :
              rows(
                  db,
                  "SELECT CAST(COLUMN_NAME AS CHAR) AS c0, CAST(COLUMN_TYPE AS CHAR) AS c1, CAST(IS_NULLABLE AS CHAR) AS c2, CAST(COLUMN_DEFAULT AS CHAR) AS c3, CAST(EXTRA AS CHAR) AS c4 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '"
                      + database
                      + "' AND TABLE_NAME = '"
                      + table
                      + "' ORDER BY ORDINAL_POSITION")) {
            columns.add(
                Json.obj(
                    "name", r[0],
                    "type", r[1],
                    "nullable", "YES".equals(r[2]),
                    "default", r[3],
                    "extra", val(r[4])));
          }
          for (String[] r :
              rows(
                  db,
                  "SELECT CAST(INDEX_NAME AS CHAR) AS c0, CAST(NON_UNIQUE AS CHAR) AS c1, CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) AS c2 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '"
                      + database
                      + "' AND TABLE_NAME = '"
                      + table
                      + "' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME")) {
            indexes.add(
                Json.obj(
                    "name", "PRIMARY".equals(r[0]) ? "(primary)" : r[0],
                    "columns", split(val(r[2])),
                    "unique", "0".equals(r[1])));
          }
        }
      }
      out.put(table, Json.obj("columns", columns, "indexes", indexes));
    }
    return out;
  }
}
