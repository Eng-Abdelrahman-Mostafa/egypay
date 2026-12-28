package io.github.engabdelrahmanmostafa.egypay.migrations;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import java.util.ArrayList;
import java.util.List;

/**
 * A table definition: columns, renames and indexes, in the order they were added, and the DDL each
 * engine gets for it. The column types and statements follow Laravel's schema grammars (as every
 * egypay port writes them), so every port creates the same columns, defaults and index names. Only
 * the column kinds egypay's tables use are here.
 */
public final class Blueprint {
  /** The fractional digits of every time column (microseconds). */
  private static final int TIME_PRECISION = 6;

  private sealed interface Command permits AddColumn, Rename, Index {}

  private record AddColumn(Column column) implements Command {}

  private record Rename(String from, String to) implements Command {}

  private record Index(boolean unique, String name, List<String> columns) implements Command {}

  private final Engine engine;
  private final List<Command> commands = new ArrayList<>();

  public Blueprint(Engine engine) {
    this.engine = engine;
  }

  public Engine engine() {
    return engine;
  }

  private Column column(String name, Column.Kind kind, int length) {
    Column c = new Column(name, kind, length);
    commands.add(new AddColumn(c));
    return c;
  }

  /** An auto-incrementing unsigned big integer primary key named id. */
  public Column id() {
    return column("id", Column.Kind.BIG_INCREMENTS, 255);
  }

  /** An auto-incrementing unsigned integer primary key. */
  public Column increments(String name) {
    return column(name, Column.Kind.INCREMENTS, 255);
  }

  public Column bigInteger(String name) {
    return column(name, Column.Kind.BIG_INTEGER, 255);
  }

  public Column integer(String name) {
    return column(name, Column.Kind.INTEGER, 255);
  }

  /** A varchar column of 255 characters. */
  public Column string(String name) {
    return column(name, Column.Kind.STRING, 255);
  }

  /** A varchar column of length characters. */
  public Column string(String name, int length) {
    return column(name, Column.Kind.STRING, length);
  }

  public Column text(String name) {
    return column(name, Column.Kind.TEXT, 255);
  }

  public Column json(String name) {
    return column(name, Column.Kind.JSON, 255);
  }

  public Column bool(String name) {
    return column(name, Column.Kind.BOOLEAN, 255);
  }

  public Column timestamp(String name) {
    return column(name, Column.Kind.TIMESTAMP, 255);
  }

  /** A boolean column with a default: true/false on PostgreSQL, 1/0 elsewhere. */
  public Column flag(String name, boolean value) {
    Column c = bool(name);
    if (engine == Engine.POSTGRES) {
      return c.defaultRaw(Boolean.toString(value));
    }
    return c.defaultRaw(value ? "1" : "0");
  }

  /** Nullable created_at and updated_at. */
  public void timestamps() {
    timestamp("created_at").nullable();
    timestamp("updated_at").nullable();
  }

  public void unique(String name, String... columns) {
    commands.add(new Index(true, name, List.of(columns)));
  }

  public void index(String name, String... columns) {
    commands.add(new Index(false, name, List.of(columns)));
  }

  public void renameColumn(String from, String to) {
    commands.add(new Rename(from, to));
  }

  // ------------------------------------------------------------------------------------------
  // DDL

  /** An identifier quoted for the engine. */
  public static String quote(Engine engine, String identifier) {
    return Database.quote(engine, identifier);
  }

  private String quoteAll(List<String> identifiers) {
    List<String> out = new ArrayList<>();
    for (String i : identifiers) {
      out.add(quote(engine, i));
    }
    return String.join(", ", out);
  }

  /** A quoted SQL string; MySQL reads a backslash as an escape, so it is doubled there. */
  public static String literal(Engine engine, String text) {
    String t = engine == Engine.MYSQL ? text.replace("\\", "\\\\") : text;
    return "'" + t.replace("'", "''") + "'";
  }

  private String columnType(Column c) {
    Engine d = engine;
    return switch (c.kind()) {
      case INCREMENTS -> d == Engine.POSTGRES ? "serial" : d == Engine.SQLITE ? "integer" : "int";
      case BIG_INCREMENTS ->
          d == Engine.POSTGRES ? "bigserial" : d == Engine.SQLITE ? "integer" : "bigint";
      case INTEGER -> d == Engine.MYSQL ? "int" : "integer";
      case BIG_INTEGER -> d == Engine.SQLITE ? "integer" : "bigint";
      case BOOLEAN -> d == Engine.POSTGRES ? "boolean" : "tinyint(1)";
      case STRING -> d == Engine.SQLITE ? "varchar" : "varchar(" + c.length() + ")";
      case TEXT -> "text";
      case JSON -> d == Engine.SQLITE ? "text" : "json";
      case TIMESTAMP ->
          d == Engine.POSTGRES
              ? "timestamp(" + TIME_PRECISION + ") without time zone"
              : d == Engine.SQLITE ? "datetime" : "datetime(" + TIME_PRECISION + ")";
    };
  }

  private String defaultSql(Column c) {
    if (c.defaultRawValue() != null) {
      return c.defaultRawValue();
    }
    if (c.defaultTextValue() != null) {
      return literal(engine, c.defaultTextValue());
    }
    return null;
  }

  /** A column's definition: its name, type and modifiers. */
  private String columnSql(Column c) {
    StringBuilder sql =
        new StringBuilder(quote(engine, c.name())).append(' ').append(columnType(c));
    String nullability = c.isNullable() ? " null" : " not null";
    String def = defaultSql(c);
    switch (engine) {
      case POSTGRES -> {
        sql.append(nullability);
        if (def != null) {
          sql.append(" default ").append(def);
        }
        if (c.autoIncrement()) {
          sql.append(" primary key");
        }
      }
      case MYSQL -> {
        if (c.autoIncrement()) {
          sql.append(" unsigned");
        }
        sql.append(nullability);
        if (def != null) {
          sql.append(" default ").append(def);
        }
        if (c.autoIncrement()) {
          sql.append(" auto_increment primary key");
        }
      }
      case SQLITE -> {
        if (c.autoIncrement()) {
          sql.append(" primary key autoincrement");
        }
        sql.append(nullability);
        if (def != null) {
          sql.append(" default ").append(def);
        }
      }
    }
    return sql.toString();
  }

  private String indexSql(String table, Index index) {
    String t = quote(engine, table);
    String name = quote(engine, index.name());
    String columns = quoteAll(index.columns());
    if (engine == Engine.MYSQL) {
      return "alter table "
          + t
          + " add "
          + (index.unique() ? "unique" : "index")
          + " "
          + name
          + " ("
          + columns
          + ")";
    }
    if (engine == Engine.SQLITE) {
      return "create "
          + (index.unique() ? "unique " : "")
          + "index "
          + name
          + " on "
          + t
          + " ("
          + columns
          + ")";
    }
    // A unique index is a constraint on PostgreSQL.
    if (index.unique()) {
      return "alter table " + t + " add constraint " + name + " unique (" + columns + ")";
    }
    return "create index " + name + " on " + t + " (" + columns + ")";
  }

  /** The statements that create table: the create table statement, then its indexes. */
  public List<String> createSql(String table) {
    List<String> columns = new ArrayList<>();
    for (Command c : commands) {
      if (c instanceof AddColumn a) {
        columns.add(columnSql(a.column()));
      }
    }
    List<String> out = new ArrayList<>();
    out.add("create table " + quote(engine, table) + " (" + String.join(", ", columns) + ")");
    for (Command c : commands) {
      if (c instanceof Index i) {
        out.add(indexSql(table, i));
      } else if (c instanceof Rename r) {
        throw new IllegalStateException("a new table can't rename the column `" + r.from() + "`");
      }
    }
    return out;
  }

  /**
   * The statements that alter table. Every change egypay makes (a nullable or constant-default
   * column, a rename, an index) is one SQLite makes in place, so no engine rebuilds the table.
   */
  public List<String> alterSql(String table) {
    String t = quote(engine, table);
    List<String> out = new ArrayList<>();
    for (Command c : commands) {
      switch (c) {
        case AddColumn a -> {
          Column col = a.column();
          if (col.autoIncrement() || (!col.isNullable() && !col.hasDefault())) {
            throw new IllegalStateException(
                "the column `" + col.name() + "` can't be added in place");
          }
          out.add(
              "alter table "
                  + t
                  + " add "
                  + (engine == Engine.MYSQL ? "" : "column ")
                  + columnSql(col));
        }
        case Rename r ->
            out.add(
                "alter table "
                    + t
                    + " rename column "
                    + quote(engine, r.from())
                    + " to "
                    + quote(engine, r.to()));
        case Index i -> out.add(indexSql(table, i));
      }
    }
    return out;
  }
}
