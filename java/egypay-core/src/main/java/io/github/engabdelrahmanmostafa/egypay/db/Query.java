package io.github.engabdelrahmanmostafa.egypay.db;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A small query on one table: where conditions (and nested groups), order, limit and row locks,
 * read as rows or run as an update or delete. Values are bound as the engine stores them ({@link
 * Database#value}); identifiers are quoted.
 */
public final class Query {
  private final Database db;
  private final String table;
  private final StringBuilder where = new StringBuilder();
  private final List<Object> params = new ArrayList<>();
  private final List<String> order = new ArrayList<>();
  private Integer limit;
  private boolean lock;

  Query(Database db, String table) {
    this.db = db;
    this.table = table;
  }

  private Query cond(String bool, String sql, Object... values) {
    if (where.length() > 0) {
      where.append(' ').append(bool).append(' ');
    }
    where.append(sql);
    for (Object v : values) {
      params.add(v);
    }
    return this;
  }

  private String q(String column) {
    return db.quote(column);
  }

  /** {@code column = value} ({@code is null} when value is null). */
  public Query where(String column, Object value) {
    return value == null ? whereNull(column) : cond("and", q(column) + " = ?", value);
  }

  /** {@code column op value}, op one of =, <>, <, <=, >, >=. */
  public Query where(String column, String op, Object value) {
    return cond("and", q(column) + " " + checkOp(op) + " ?", value);
  }

  /** {@code or column op value}. */
  public Query orWhere(String column, String op, Object value) {
    return cond("or", q(column) + " " + checkOp(op) + " ?", value);
  }

  /** {@code or column = value}. */
  public Query orWhere(String column, Object value) {
    return value == null ? orWhereNull(column) : cond("or", q(column) + " = ?", value);
  }

  /** {@code column in (values)} (false when values is empty). */
  public Query whereIn(String column, Collection<?> values) {
    if (values.isEmpty()) {
      return cond("and", "1 = 0");
    }
    StringBuilder marks = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      marks.append(i == 0 ? "?" : ", ?");
    }
    return cond("and", q(column) + " in (" + marks + ")", values.toArray());
  }

  public Query whereNull(String column) {
    return cond("and", q(column) + " is null");
  }

  public Query orWhereNull(String column) {
    return cond("or", q(column) + " is null");
  }

  public Query whereNotNull(String column) {
    return cond("and", q(column) + " is not null");
  }

  /** {@code and (group)}. */
  public Query where(Consumer<Query> group) {
    return nest("and", group);
  }

  /** {@code or (group)}. */
  public Query orWhere(Consumer<Query> group) {
    return nest("or", group);
  }

  private Query nest(String bool, Consumer<Query> group) {
    Query inner = new Query(db, table);
    group.accept(inner);
    if (inner.where.length() == 0) {
      return this;
    }
    return cond(bool, "(" + inner.where + ")", inner.params.toArray());
  }

  private static String checkOp(String op) {
    return switch (op) {
      case "=", "<>", "!=", "<", "<=", ">", ">=" -> op;
      default -> throw new IllegalArgumentException("unsupported operator `" + op + "`");
    };
  }

  public Query orderBy(String column) {
    order.add(q(column) + " asc");
    return this;
  }

  public Query orderByDesc(String column) {
    order.add(q(column) + " desc");
    return this;
  }

  public Query limit(int n) {
    limit = n;
    return this;
  }

  /**
   * Lock the rows read until the transaction ends ({@code for update}; SQLite serializes writers).
   */
  public Query lockForUpdate() {
    lock = true;
    return this;
  }

  private String whereSql() {
    return where.length() == 0 ? "" : " where " + where;
  }

  /** The select statement. */
  public String selectSql(String columns) {
    StringBuilder sql =
        new StringBuilder("select ").append(columns).append(" from ").append(q(table));
    sql.append(whereSql());
    if (!order.isEmpty()) {
      sql.append(" order by ").append(String.join(", ", order));
    }
    if (limit != null) {
      sql.append(" limit ").append(limit.intValue());
    }
    if (lock) {
      sql.append(db.forUpdate());
    }
    return sql.toString();
  }

  /** Every matching row. */
  public List<Row> get() {
    return db.select(selectSql("*"), params.toArray());
  }

  /** The first matching row, or null. */
  public Row first() {
    Integer saved = limit;
    limit = 1;
    try {
      return db.first(selectSql("*"), params.toArray());
    } finally {
      limit = saved;
    }
  }

  /** The first matching row's columns, or null. */
  public Row first(String... columns) {
    StringBuilder cols = new StringBuilder();
    for (String c : columns) {
      if (cols.length() > 0) {
        cols.append(", ");
      }
      cols.append(q(c));
    }
    Integer saved = limit;
    limit = 1;
    try {
      return db.first(selectSql(cols.toString()), params.toArray());
    } finally {
      limit = saved;
    }
  }

  /** How many rows match. */
  public long count() {
    Row row = db.first(selectSql("count(*) as n"), params.toArray());
    return row == null ? 0 : row.longValue("n");
  }

  /** Update the matching rows; the number updated. */
  public int update(Map<String, ?> values) {
    if (values.isEmpty()) {
      return 0;
    }
    StringBuilder set = new StringBuilder();
    List<Object> all = new ArrayList<>();
    for (Map.Entry<String, ?> e : values.entrySet()) {
      if (set.length() > 0) {
        set.append(", ");
      }
      set.append(q(e.getKey())).append(" = ?");
      all.add(e.getValue());
    }
    all.addAll(params);
    return db.execute("update " + q(table) + " set " + set + whereSql(), all.toArray());
  }

  /** Add n to column on the matching rows; the number updated. */
  public int increment(String column, long n) {
    List<Object> all = new ArrayList<>();
    all.add(n);
    all.addAll(params);
    return db.execute(
        "update " + q(table) + " set " + q(column) + " = " + q(column) + " + ?" + whereSql(),
        all.toArray());
  }

  /** Delete the matching rows; the number deleted. */
  public int delete() {
    return db.execute("delete from " + q(table) + whereSql(), params.toArray());
  }
}
