package io.github.engabdelrahmanmostafa.egypay.db;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * A database egypay stores its tables in: a JDBC {@link DataSource} on SQLite, MySQL or PostgreSQL,
 * its transactions tracked per thread, and the conversions that keep every engine's values the same
 * (long amounts, UTC wall-clock timestamps, booleans).
 *
 * <p>Timestamps are stored as UTC wall-clock text {@code YYYY-MM-DD HH:MM:SS} and bound as text
 * (MySQL, SQLite) or a zone-less {@link LocalDateTime} (PostgreSQL), never as {@code
 * java.sql.Timestamp}, so the JVM's default time zone never shifts them.
 */
public final class Database {
  /** The database engines egypay supports. */
  public enum Engine {
    SQLITE("sqlite"),
    MYSQL("mysql"),
    POSTGRES("postgres");

    private final String wire;

    Engine(String wire) {
      this.wire = wire;
    }

    /** The engine's name: sqlite, mysql or postgres. */
    public String wire() {
      return wire;
    }

    @Override
    public String toString() {
      return wire;
    }

    /** An engine by name. */
    public static Engine of(String name) {
      for (Engine e : values()) {
        if (e.wire.equals(name)) {
          return e;
        }
      }
      throw EgypayException.config(
          "egypay supports sqlite, mysql and postgres, not `" + name + "`");
    }
  }

  /** Why the database refused a statement, when it is one egypay treats specially. */
  public enum Failure {
    NONE,
    DEADLOCK,
    LOCK_TIMEOUT,
    LOST_CONNECTION
  }

  /** Hands after-commit work to an application transaction manager (the Spring starter's). */
  @FunctionalInterface
  public interface CommitHook {
    /**
     * Run work after the application transaction the current thread runs in commits (and never when
     * it rolls back); return false when there is no such transaction to wait for.
     */
    boolean afterCommit(Runnable work);
  }

  /**
   * Finds the connection of an application transaction running on the current thread (the Spring
   * starter's, over Spring's transaction synchronization), so egypay joins it.
   */
  @FunctionalInterface
  public interface Joiner {
    /** The connection of the application transaction to join, or null when there is none. */
    Connection current();
  }

  /**
   * How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy).
   */
  public static final int ATTEMPTS = 8;

  /** How long a SQLite connection waits for another writer, in milliseconds. */
  public static final int SQLITE_BUSY_TIMEOUT_MS = 5000;

  private static final AtomicLong RETRIES = new AtomicLong();

  private final DataSource dataSource;
  private final Engine engine;
  private final AtomicInteger savepoints = new AtomicInteger();
  private final Map<Connection, List<Runnable>> pending =
      Collections.synchronizedMap(new IdentityHashMap<>());
  private volatile CommitHook commitHook;
  private volatile Joiner joiner;

  /**
   * Join the application transaction joiner finds: a {@link #transaction} started while one runs
   * becomes {@link #withinTransaction} on its connection, and queries outside egypay's transactions
   * use that connection too.
   */
  public void setJoiner(Joiner joiner) {
    this.joiner = joiner;
  }

  private Connection joined() {
    Joiner j = joiner;
    return j == null ? null : j.current();
  }

  /** A database on dataSource; the engine is read from the first connection's metadata. */
  public Database(DataSource dataSource) {
    this(dataSource, detect(dataSource));
  }

  /** A database on dataSource of a known engine. */
  public Database(DataSource dataSource, Engine engine) {
    if (dataSource == null) {
      throw EgypayException.config("egypay needs a DataSource");
    }
    this.dataSource = dataSource;
    this.engine = engine;
  }

  /**
   * A database on a JDBC URL through a minimal built-in connection source ({@link
   * SimpleDataSource}); an in-memory SQLite URL shares one connection. Production applications
   * should pass their pool to {@link #Database(DataSource)} instead.
   */
  public static Database fromUrl(String jdbcUrl, String user, String password) {
    return new Database(SimpleDataSource.of(jdbcUrl, user, password));
  }

  /** {@link #fromUrl(String, String, String)} without credentials (SQLite). */
  public static Database fromUrl(String jdbcUrl) {
    return fromUrl(jdbcUrl, null, null);
  }

  private static Engine detect(DataSource ds) {
    if (ds == null) {
      throw EgypayException.config("egypay needs a DataSource");
    }
    try (Connection c = ds.getConnection()) {
      return engineOf(c);
    } catch (SQLException e) {
      throw wrap(e);
    }
  }

  /** The engine of a connection, from its metadata. */
  public static Engine engineOf(Connection c) throws SQLException {
    String name = c.getMetaData().getDatabaseProductName();
    String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
    if (n.contains("sqlite")) {
      return Engine.SQLITE;
    }
    if (n.contains("mysql") || n.contains("maria")) {
      return Engine.MYSQL;
    }
    if (n.contains("postgres")) {
      return Engine.POSTGRES;
    }
    throw EgypayException.config(
        "egypay supports SQLite, MySQL and PostgreSQL, not the database `" + name + "`");
  }

  public Engine engine() {
    return engine;
  }

  public DataSource dataSource() {
    return dataSource;
  }

  /** Install the hook that defers after-commit work to the application's transaction manager. */
  public void setCommitHook(CommitHook hook) {
    this.commitHook = hook;
  }

  // ------------------------------------------------------------------------------------------
  // Failures

  /** How many times, in this process, a transaction ran again because the database cancelled it. */
  public static long transactionRetries() {
    return RETRIES.get();
  }

  /** The kind of failure an error from a driver is (its cause chain is searched). */
  public static Failure failureOf(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      Failure f = failureOne(t);
      if (f != Failure.NONE) {
        return f;
      }
      if (t.getCause() == t) {
        break;
      }
    }
    return Failure.NONE;
  }

  private static Failure failureOne(Throwable t) {
    if (!(t instanceof SQLException e)) {
      return Failure.NONE;
    }
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    int code = e.getErrorCode();
    String cls = e.getClass().getName();
    String message = e.getMessage() == null ? "" : e.getMessage();
    if (cls.startsWith("org.sqlite.") || message.contains("[SQLITE_")) {
      int base = code & 0xff;
      if (base == 5
          || base == 6
          || message.contains("SQLITE_BUSY")
          || message.contains("SQLITE_LOCKED")) {
        return Failure.LOCK_TIMEOUT;
      }
      return Failure.NONE;
    }
    // PostgreSQL SQLSTATEs.
    switch (state) {
      case "40P01", "40001" -> {
        return Failure.DEADLOCK;
      }
      case "55P03" -> {
        return Failure.LOCK_TIMEOUT;
      }
      case "57P01", "57P02", "57P03", "08006", "08003", "08S01" -> {
        return Failure.LOST_CONNECTION;
      }
      default -> {}
    }
    // MySQL error numbers.
    if (code == 1213) {
      return Failure.DEADLOCK;
    }
    if (code == 1205) {
      return Failure.LOCK_TIMEOUT;
    }
    if (code == 2006 || code == 2013) {
      return Failure.LOST_CONNECTION;
    }
    return Failure.NONE;
  }

  /** A database error as an egypay {@code database} error (egypay errors pass through). */
  public static EgypayException wrap(Throwable error) {
    if (error instanceof EgypayException e) {
      return e;
    }
    return EgypayException.database(error, failureOf(error) != Failure.NONE);
  }

  private static boolean retryable(Throwable error) {
    if (error instanceof EgypayException e) {
      if (e.code() != EgypayException.Code.DATABASE) {
        return false;
      }
      if (e.retryable()) {
        return true;
      }
      Failure f = failureOf(e.getCause());
      return f == Failure.DEADLOCK || f == Failure.LOCK_TIMEOUT;
    }
    Failure f = failureOf(error);
    return f == Failure.DEADLOCK || f == Failure.LOCK_TIMEOUT;
  }

  // ------------------------------------------------------------------------------------------
  // Transactions

  /** Work that runs inside a transaction and returns nothing. */
  @FunctionalInterface
  public interface Work {
    void run() throws Exception;
  }

  private TxFrame frame() {
    for (TxFrame f = TxFrame.current(); f != null; f = f.parent) {
      if (f.database == this) {
        return f;
      }
    }
    return null;
  }

  /** Whether code on this thread runs inside a transaction on this database (or one it joins). */
  public boolean inTransaction() {
    return frame() != null || joined() != null;
  }

  /** The connection of the current transaction on this database, or null. */
  public Connection currentConnection() {
    TxFrame f = frame();
    return f == null ? null : f.connection;
  }

  /**
   * Run fn in a transaction; queries made in fn join it. A transaction the database cancels
   * (deadlock, lock timeout, busy) runs again from the start, up to {@link #ATTEMPTS} times;
   * nested, fn runs once inside a savepoint and only the outermost transaction runs again.
   * Callbacks given to {@link #afterCommit} run after the outermost commit, outside any
   * transaction.
   */
  public <T> T transaction(Callable<T> fn) {
    TxFrame outer = frame();
    if (outer != null) {
      return nested(outer, fn);
    }
    Connection app = joined();
    if (app != null) {
      return withinTransaction(app, fn);
    }
    for (int attempt = 1; ; attempt++) {
      List<Runnable> hooks = new ArrayList<>();
      T result;
      try {
        result = outermost(fn, hooks);
      } catch (Throwable error) {
        if (attempt < ATTEMPTS && retryable(error)) {
          RETRIES.incrementAndGet();
          sleep(5L * attempt + ThreadLocalRandom.current().nextInt(7));
          continue;
        }
        throw wrapAny(error);
      }
      runHooks(hooks);
      return result;
    }
  }

  /** {@link #transaction(Callable)} for work without a result. */
  public void run(Work work) {
    transaction(
        () -> {
          work.run();
          return null;
        });
  }

  private <T> T outermost(Callable<T> fn, List<Runnable> hooks) throws Exception {
    try (Connection c = dataSource.getConnection()) {
      boolean auto = c.getAutoCommit();
      begin(c);
      TxFrame prev = TxFrame.enter(new TxFrame(c, this, false, hooks, TxFrame.current()));
      T result;
      try {
        result = fn.call();
      } catch (Throwable error) {
        TxFrame.restore(prev);
        rollbackQuietly(c, error);
        restoreAutoCommit(c, auto);
        throw error;
      }
      TxFrame.restore(prev);
      try {
        commit(c);
      } catch (SQLException error) {
        rollbackQuietly(c, error);
        restoreAutoCommit(c, auto);
        throw error;
      }
      restoreAutoCommit(c, auto);
      return result;
    }
  }

  private void begin(Connection c) throws SQLException {
    if (engine == Engine.SQLITE) {
      // SQLite: take the write lock at the start (BEGIN IMMEDIATE), so two writers never both
      // read under a shared lock and then deadlock upgrading it.
      if (!c.getAutoCommit()) {
        c.setAutoCommit(true);
      }
      try (Statement s = c.createStatement()) {
        s.execute("PRAGMA busy_timeout = " + SQLITE_BUSY_TIMEOUT_MS);
        s.execute("BEGIN IMMEDIATE");
      }
      return;
    }
    c.setAutoCommit(false);
  }

  private void commit(Connection c) throws SQLException {
    if (engine == Engine.SQLITE) {
      try (Statement s = c.createStatement()) {
        s.execute("COMMIT");
      }
      return;
    }
    c.commit();
  }

  private void rollbackQuietly(Connection c, Throwable error) {
    try {
      if (engine == Engine.SQLITE) {
        try (Statement s = c.createStatement()) {
          s.execute("ROLLBACK");
        }
      } else {
        c.rollback();
      }
    } catch (SQLException e) {
      if (e != error) {
        error.addSuppressed(e);
      }
    }
  }

  private void restoreAutoCommit(Connection c, boolean auto) {
    try {
      if (c.getAutoCommit() != auto) {
        c.setAutoCommit(auto);
      }
    } catch (SQLException e) {
      // the connection is closed next
    }
  }

  private <T> T nested(TxFrame outer, Callable<T> fn) {
    Connection c = outer.connection;
    String name = "egypay_sp_" + savepoints.incrementAndGet();
    try {
      exec(c, "SAVEPOINT " + name);
    } catch (SQLException e) {
      throw wrap(e);
    }
    TxFrame prev =
        TxFrame.enter(new TxFrame(c, this, outer.foreign, outer.afterCommit, TxFrame.current()));
    T result;
    try {
      result = fn.call();
    } catch (Throwable error) {
      TxFrame.restore(prev);
      try {
        exec(c, "ROLLBACK TO SAVEPOINT " + name);
        exec(c, "RELEASE SAVEPOINT " + name);
      } catch (SQLException e) {
        error.addSuppressed(e);
      }
      throw wrapAny(error);
    }
    TxFrame.restore(prev);
    try {
      exec(c, "RELEASE SAVEPOINT " + name);
    } catch (SQLException e) {
      throw wrap(e);
    }
    return result;
  }

  private static void exec(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static RuntimeException wrapAny(Throwable error) {
    if (error instanceof Error e) {
      throw e;
    }
    return wrap(error);
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw EgypayException.database(e, false);
    }
  }

  /**
   * Run fn inside the application's transaction on connection trx: egypay's queries join it,
   * provider calls are refused inside it, and work given to {@link #afterCommit} waits for the
   * commit. egypay never commits or rolls back trx.
   *
   * <p>The deferred work runs: through the {@link CommitHook} when one is installed and reports a
   * transaction; at once when trx is in auto-commit mode (nothing to wait for); otherwise when the
   * application calls {@link #committed(Connection)} after committing ({@link
   * #rolledBack(Connection)} drops it).
   */
  public <T> T withinTransaction(Connection trx, Callable<T> fn) {
    List<Runnable> hooks = new ArrayList<>();
    TxFrame prev = TxFrame.enter(new TxFrame(trx, this, true, hooks, TxFrame.current()));
    T result;
    try {
      result = fn.call();
    } catch (Throwable error) {
      TxFrame.restore(prev);
      throw wrapAny(error);
    }
    TxFrame.restore(prev);
    if (!hooks.isEmpty()) {
      Runnable work = () -> runHooks(hooks);
      CommitHook hook = commitHook;
      if (hook != null && hook.afterCommit(work)) {
        return result;
      }
      boolean auto;
      try {
        auto = trx.getAutoCommit();
      } catch (SQLException e) {
        auto = false;
      }
      if (auto) {
        work.run();
      } else {
        pending.computeIfAbsent(trx, k -> new ArrayList<>()).addAll(hooks);
      }
    }
    return result;
  }

  /** The application committed the transaction on trx: run the work egypay deferred to it. */
  public void committed(Connection trx) {
    List<Runnable> hooks = pending.remove(trx);
    if (hooks != null) {
      runHooks(hooks);
    }
  }

  /** The application rolled back the transaction on trx: drop the work egypay deferred to it. */
  public void rolledBack(Connection trx) {
    pending.remove(trx);
  }

  /** Run cb after the current transaction on this database commits (now when there is none). */
  public void afterCommit(Runnable cb) {
    TxFrame f = frame();
    if (f == null) {
      Connection app = joined();
      if (app != null) {
        withinTransaction(
            app,
            () -> {
              afterCommit(cb);
              return null;
            });
        return;
      }
      cb.run();
      return;
    }
    f.afterCommit.add(cb);
  }

  private static void runHooks(List<Runnable> hooks) {
    for (Runnable hook : hooks) {
      TxFrame.outside(hook);
    }
  }

  // ------------------------------------------------------------------------------------------
  // Queries

  /** Work on a connection. */
  @FunctionalInterface
  public interface ConnectionWork<T> {
    T apply(Connection c) throws SQLException;
  }

  /**
   * Run work on the connection queries use now: the current transaction's, or one borrowed from the
   * data source (and closed after).
   */
  public <T> T withConnection(ConnectionWork<T> work) {
    TxFrame f = frame();
    try {
      if (f != null) {
        return work.apply(f.connection);
      }
      Connection app = joined();
      if (app != null) {
        return work.apply(app);
      }
      try (Connection c = dataSource.getConnection()) {
        if (engine == Engine.SQLITE) {
          exec(c, "PRAGMA busy_timeout = " + SQLITE_BUSY_TIMEOUT_MS);
        }
        return work.apply(c);
      }
    } catch (SQLException e) {
      throw wrap(e);
    }
  }

  /** A query on table, joining the current transaction. */
  public Query table(String name) {
    return new Query(this, name);
  }

  /** An identifier quoted for the engine. */
  public String quote(String identifier) {
    return quote(engine, identifier);
  }

  /** An identifier quoted for engine. */
  public static String quote(Engine engine, String identifier) {
    if (engine == Engine.MYSQL) {
      return "`" + identifier.replace("`", "``") + "`";
    }
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  /** The rows a query returns. */
  public List<Row> select(String sql, Object... params) {
    return withConnection(
        c -> {
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
              return rows(rs);
            }
          }
        });
  }

  /** The first row a query returns, or null. */
  public Row first(String sql, Object... params) {
    List<Row> rows = select(sql, params);
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** Run a statement; the number of rows it changed. */
  public int execute(String sql, Object... params) {
    return withConnection(
        c -> {
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, params);
            return ps.executeUpdate();
          }
        });
  }

  /** Insert a row; the number inserted. */
  public int insert(String table, Map<String, ?> values) {
    InsertSql q = insertSql(table, values, "insert into", "");
    return execute(q.sql, q.params);
  }

  /** Insert a row unless a unique index already holds it; the number of rows inserted. */
  public int insertOrIgnore(String table, Map<String, ?> values) {
    InsertSql q =
        switch (engine) {
          case SQLITE -> insertSql(table, values, "insert or ignore into", "");
          case MYSQL -> insertSql(table, values, "insert ignore into", "");
          case POSTGRES -> insertSql(table, values, "insert into", " on conflict do nothing");
        };
    return execute(q.sql, q.params);
  }

  /** Insert a row; its id. */
  public long insertGetId(String table, Map<String, ?> values) {
    if (engine == Engine.MYSQL) {
      InsertSql q = insertSql(table, values, "insert into", "");
      return withConnection(
          c -> {
            try (PreparedStatement ps =
                c.prepareStatement(q.sql, Statement.RETURN_GENERATED_KEYS)) {
              bind(ps, q.params);
              ps.executeUpdate();
              try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? toLong(rs.getObject(1)) : 0L;
              }
            }
          });
    }
    InsertSql q = insertSql(table, values, "insert into", " returning " + quote("id"));
    Row row = first(q.sql, q.params);
    return row == null ? 0L : toLong(row.get("id"));
  }

  private record InsertSql(String sql, Object[] params) {}

  private InsertSql insertSql(String table, Map<String, ?> values, String verb, String suffix) {
    StringBuilder cols = new StringBuilder();
    StringBuilder marks = new StringBuilder();
    List<Object> params = new ArrayList<>();
    for (Map.Entry<String, ?> e : values.entrySet()) {
      if (cols.length() > 0) {
        cols.append(", ");
        marks.append(", ");
      }
      cols.append(quote(e.getKey()));
      marks.append('?');
      params.add(e.getValue());
    }
    String sql = verb + " " + quote(table) + " (" + cols + ") values (" + marks + ")" + suffix;
    return new InsertSql(sql, params.toArray());
  }

  /** The row-locking clause a select ends with: {@code for update}, nothing on SQLite. */
  public String forUpdate() {
    return engine == Engine.SQLITE ? "" : " for update";
  }

  /** Bind params to a statement, each as the engine stores it. */
  public void bind(PreparedStatement ps, Object... params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      Object v = value(params[i]);
      if (engine == Engine.POSTGRES
          && params[i] instanceof io.github.engabdelrahmanmostafa.egypay.json.Json
          && v != null) {
        // JSON text of unspecified type, so PostgreSQL takes it for json and text columns alike.
        ps.setObject(i + 1, v, Types.OTHER);
      } else if (v == null) {
        ps.setNull(i + 1, Types.NULL);
      } else if (v instanceof String s) {
        ps.setString(i + 1, s);
      } else if (v instanceof Long n) {
        ps.setLong(i + 1, n);
      } else if (v instanceof Integer n) {
        ps.setInt(i + 1, n);
      } else if (v instanceof Boolean b) {
        ps.setBoolean(i + 1, b);
      } else if (v instanceof LocalDateTime t) {
        ps.setObject(i + 1, t);
      } else if (v instanceof BigDecimal d) {
        ps.setBigDecimal(i + 1, d);
      } else if (v instanceof byte[] b) {
        ps.setBytes(i + 1, b);
      } else {
        ps.setObject(i + 1, v);
      }
    }
  }

  /**
   * One value as the engine stores it: an instant as UTC wall-clock text (a zone-less LocalDateTime
   * on PostgreSQL), a boolean as 1/0 except on PostgreSQL, a Json value as its text (write json
   * columns with Json values: PostgreSQL refuses a plain string there).
   */
  public Object value(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Instant at) {
      return engine == Engine.POSTGRES
          ? LocalDateTime.ofInstant(
              at.truncatedTo(java.time.temporal.ChronoUnit.SECONDS), ZoneOffset.UTC)
          : timestampText(at);
    }
    if (value instanceof LocalDateTime t) {
      return engine == Engine.POSTGRES ? t : TEXT.format(t);
    }
    if (value instanceof Boolean b && engine != Engine.POSTGRES) {
      return b ? 1 : 0;
    }
    if (value instanceof BigInteger n) {
      return n.longValueExact();
    }
    if (value instanceof Short n) {
      return n.intValue();
    }
    if (value instanceof io.github.engabdelrahmanmostafa.egypay.json.Json j) {
      return io.github.engabdelrahmanmostafa.egypay.json.JsonCodec.encode(j);
    }
    if (value instanceof io.github.engabdelrahmanmostafa.egypay.json.Wire w) {
      return w.wire();
    }
    return value;
  }

  /** The rows of a result set, with lower-cased column labels. */
  public static List<Row> rows(ResultSet rs) throws SQLException {
    ResultSetMetaData md = rs.getMetaData();
    int n = md.getColumnCount();
    String[] names = new String[n];
    boolean[] temporal = new boolean[n];
    for (int i = 0; i < n; i++) {
      names[i] = md.getColumnLabel(i + 1).toLowerCase(Locale.ROOT);
      int t = md.getColumnType(i + 1);
      temporal[i] =
          t == Types.TIMESTAMP
              || t == Types.TIMESTAMP_WITH_TIMEZONE
              || t == Types.DATE
              || t == Types.TIME
              || t == Types.TIME_WITH_TIMEZONE;
    }
    List<Row> out = new ArrayList<>();
    while (rs.next()) {
      Row row = new Row();
      for (int i = 0; i < n; i++) {
        Object v = temporal[i] ? rs.getString(i + 1) : rs.getObject(i + 1);
        row.put(names[i], v);
      }
      out.add(row);
    }
    return out;
  }

  // ------------------------------------------------------------------------------------------
  // Conversions

  private static final DateTimeFormatter TEXT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final Pattern STORED =
      Pattern.compile("^(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d+))?");

  /** A UTC timestamp as stored: {@code YYYY-MM-DD HH:MM:SS}. */
  public static String timestampText(Instant at) {
    return TEXT.format(LocalDateTime.ofInstant(at, ZoneOffset.UTC));
  }

  /** A stored timestamp (UTC wall-clock text, or a driver's date-time value) as an instant. */
  public static Instant toInstant(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Instant i) {
      return i;
    }
    if (value instanceof LocalDateTime t) {
      return t.toInstant(ZoneOffset.UTC);
    }
    if (value instanceof OffsetDateTime t) {
      return t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
    if (value instanceof ZonedDateTime t) {
      return t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
    if (value instanceof java.sql.Timestamp t) {
      // A driver read a zone-less timestamp as local time: read the wall clock back as UTC.
      return t.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
    String text = toText(value);
    if (text == null) {
      return null;
    }
    text = text.trim();
    if (text.isEmpty()) {
      return null;
    }
    Matcher m = STORED.matcher(text);
    if (!m.find()) {
      try {
        return Instant.parse(text);
      } catch (java.time.format.DateTimeParseException e) {
        return null;
      }
    }
    int nanos = 0;
    if (m.group(7) != null) {
      String f = m.group(7);
      f = f.length() > 9 ? f.substring(0, 9) : f;
      StringBuilder sb = new StringBuilder(f);
      while (sb.length() < 9) {
        sb.append('0');
      }
      nanos = Integer.parseInt(sb.toString());
      // Keep millisecond precision, like the other implementations.
      nanos = nanos / 1_000_000 * 1_000_000;
    }
    return LocalDateTime.of(
            Integer.parseInt(m.group(1)),
            Integer.parseInt(m.group(2)),
            Integer.parseInt(m.group(3)),
            Integer.parseInt(m.group(4)),
            Integer.parseInt(m.group(5)),
            Integer.parseInt(m.group(6)),
            nanos)
        .toInstant(ZoneOffset.UTC);
  }

  /** A stored integer (number or decimal text) as a long; 0 when it is none. */
  public static long toLong(Object value) {
    Long n = toLongOrNull(value);
    return n == null ? 0L : n;
  }

  /** A stored integer as a long, or null. */
  public static Long toLongOrNull(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Long n) {
      return n;
    }
    if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
      return ((Number) value).longValue();
    }
    if (value instanceof BigInteger n) {
      return n.longValue();
    }
    if (value instanceof BigDecimal d) {
      return d.toBigInteger().longValue();
    }
    if (value instanceof Number n) {
      return (long) n.doubleValue();
    }
    if (value instanceof Boolean b) {
      return b ? 1L : 0L;
    }
    String text = toText(value);
    if (text == null) {
      return null;
    }
    text = text.trim();
    if (text.matches("-?\\d+")) {
      try {
        return Long.parseLong(text);
      } catch (NumberFormatException e) {
        return 0L;
      }
    }
    return 0L;
  }

  /** A stored boolean (true/false, 0/1, '0'/'1'). */
  public static boolean toBool(Object value) {
    if (value == null) {
      return false;
    }
    if (value instanceof Boolean b) {
      return b;
    }
    if (value instanceof Number n) {
      return n.longValue() != 0;
    }
    String text = toText(value);
    return text != null
        && !text.isEmpty()
        && !text.equals("0")
        && !text.equalsIgnoreCase("false")
        && !text.equalsIgnoreCase("f");
  }

  /** A stored string (or a driver's text-like object), or null. */
  public static String toText(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof String s) {
      return s;
    }
    if (value instanceof byte[] b) {
      return new String(b, StandardCharsets.UTF_8);
    }
    if (value instanceof java.sql.Clob clob) {
      try {
        return clob.getSubString(1, (int) clob.length());
      } catch (SQLException e) {
        throw wrap(e);
      }
    }
    return String.valueOf(value);
  }
}
