package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.SimpleDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Fresh, throwaway databases for tests: SQLite always, MySQL and PostgreSQL when {@code
 * EGYPAY_TEST_MYSQL_URL} / {@code EGYPAY_TEST_POSTGRES_URL} name a server. Either a JDBC URL
 * ({@code jdbc:mysql://127.0.0.1:3306/mysql?user=root&password=root}) or a URL like {@code
 * mysql://root:root@127.0.0.1:3306/mysql} / {@code
 * postgres://postgres:postgres@127.0.0.1:5432/postgres} is accepted; each fresh database replaces
 * the URL's database part with a new database, dropped when it is closed. The JDBC driver of each
 * engine must be on the class path.
 */
public final class TestDatabases {
  private TestDatabases() {}

  /** The engines, in the order tests run them. */
  public static final List<Engine> ENGINES = List.of(Engine.SQLITE, Engine.MYSQL, Engine.POSTGRES);

  private static final AtomicInteger NEXT = new AtomicInteger();

  /** A server: a JDBC URL and the credentials it was given. */
  public record Server(String jdbcUrl, String user, String password) {}

  /**
   * The server URL configured for engine: "" for SQLite (always available), null when the engine is
   * not configured in this run.
   */
  public static String server(Engine engine) {
    return switch (engine) {
      case SQLITE -> "";
      case MYSQL -> blankToNull(System.getenv("EGYPAY_TEST_MYSQL_URL"));
      case POSTGRES -> blankToNull(System.getenv("EGYPAY_TEST_POSTGRES_URL"));
    };
  }

  /** Whether engine can be tested in this run. */
  public static boolean configured(Engine engine) {
    return server(engine) != null;
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  /** A server URL (JDBC or {@code scheme://user:password@host:port/db}) as a JDBC server. */
  public static Server parse(Engine engine, String url) {
    String jdbc;
    String user = null;
    String password = null;
    if (url.startsWith("jdbc:")) {
      jdbc = url;
    } else {
      URI u = URI.create(url);
      String scheme = engine == Engine.MYSQL ? "mysql" : "postgresql";
      String info = u.getRawUserInfo();
      if (info != null) {
        int colon = info.indexOf(':');
        user = decode(colon < 0 ? info : info.substring(0, colon));
        password = colon < 0 ? null : decode(info.substring(colon + 1));
      }
      int port = u.getPort();
      String host = u.getHost();
      String path = u.getRawPath() == null ? "" : u.getRawPath();
      String query = u.getRawQuery();
      jdbc =
          "jdbc:"
              + scheme
              + "://"
              + host
              + (port < 0 ? "" : ":" + port)
              + (path.isEmpty() ? "/" : path)
              + (query == null ? "" : "?" + query);
    }
    if (engine == Engine.MYSQL && !jdbc.contains("allowPublicKeyRetrieval")) {
      jdbc += (jdbc.contains("?") ? "&" : "?") + "allowPublicKeyRetrieval=true";
    }
    return new Server(jdbc, user, password);
  }

  private static String decode(String s) {
    return URLDecoder.decode(s, StandardCharsets.UTF_8);
  }

  /** A JDBC URL with its database replaced by name. */
  public static String withDatabaseName(String jdbcUrl, String name) {
    int q = jdbcUrl.indexOf('?');
    String base = q < 0 ? jdbcUrl : jdbcUrl.substring(0, q);
    String query = q < 0 ? "" : jdbcUrl.substring(q);
    int scheme = base.indexOf("://");
    int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 3);
    if (slash < 0) {
      return base + "/" + name + query;
    }
    return base.substring(0, slash + 1) + name + query;
  }

  /** A fresh database: its {@link Database}, its name, and {@link #close} to drop it. */
  public static final class FreshDatabase implements AutoCloseable {
    private final Engine engine;
    private final String name;
    private final String jdbcUrl;
    private final SimpleDataSource dataSource;
    private final Database database;
    private final Runnable cleanup;

    FreshDatabase(
        Engine engine, String name, String jdbcUrl, SimpleDataSource ds, Runnable cleanup) {
      this.engine = engine;
      this.name = name;
      this.jdbcUrl = jdbcUrl;
      this.dataSource = ds;
      this.database = new Database(ds, engine);
      this.cleanup = cleanup;
    }

    public Engine engine() {
      return engine;
    }

    /** The database's name (the SQLite file's base name). */
    public String name() {
      return name;
    }

    /** The JDBC URL of the database. */
    public String jdbcUrl() {
      return jdbcUrl;
    }

    public SimpleDataSource dataSource() {
      return dataSource;
    }

    public Database database() {
      return database;
    }

    /** Close its connections and drop it. */
    @Override
    public void close() {
      dataSource.close();
      cleanup.run();
    }
  }

  /** A new empty database on engine. */
  public static FreshDatabase fresh(Engine engine) {
    String url = server(engine);
    if (url == null) {
      throw new IllegalStateException(engine + " is not configured");
    }
    String name =
        "egypay_java_"
            + ProcessHandle.current().pid()
            + "_"
            + NEXT.incrementAndGet()
            + "_"
            + Integer.toString(ThreadLocalRandom.current().nextInt(1 << 20, 1 << 30), 36);
    name = name.toLowerCase(Locale.ROOT);
    if (engine == Engine.SQLITE) {
      Path dir;
      try {
        dir = Files.createTempDirectory("egypay-db-");
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      String jdbc = "jdbc:sqlite:" + dir.resolve(name + ".sqlite");
      return new FreshDatabase(
          engine, name, jdbc, SimpleDataSource.of(jdbc, null, null), () -> deleteTree(dir));
    }
    Server server = parse(engine, url);
    String dbName = name;
    admin(server, "CREATE DATABASE " + dbName);
    String jdbc = withDatabaseName(server.jdbcUrl(), dbName);
    SimpleDataSource ds = SimpleDataSource.of(jdbc, server.user(), server.password());
    String drop =
        engine == Engine.POSTGRES
            ? "DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)"
            : "DROP DATABASE IF EXISTS " + dbName;
    return new FreshDatabase(engine, dbName, jdbc, ds, () -> admin(server, drop));
  }

  private static void admin(Server server, String sql) {
    try (SimpleDataSource ds =
            SimpleDataSource.of(server.jdbcUrl(), server.user(), server.password());
        Connection c = ds.getConnection();
        Statement s = c.createStatement()) {
      c.setAutoCommit(true);
      s.execute(sql);
    } catch (SQLException e) {
      throw Database.wrap(e);
    }
  }

  private static void deleteTree(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException e) {
                  // best effort
                }
              });
    } catch (IOException e) {
      // best effort
    }
  }
}
