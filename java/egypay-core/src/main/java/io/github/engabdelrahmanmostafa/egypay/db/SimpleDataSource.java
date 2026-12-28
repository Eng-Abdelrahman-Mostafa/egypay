package io.github.engabdelrahmanmostafa.egypay.db;

import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Properties;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * A minimal {@link DataSource} over {@link DriverManager} for tests, scripts and small
 * applications: it keeps a few idle connections for reuse and, for an in-memory SQLite URL, shares
 * one connection (each new in-memory connection would be an empty database), handing it to one
 * borrower at a time. Production applications should use a real connection pool.
 */
public final class SimpleDataSource implements DataSource, AutoCloseable {
  private static final int MAX_IDLE = 8;

  private final String url;
  private final Properties properties;
  private final boolean shared;
  private final Deque<Connection> idle = new ArrayDeque<>();
  private final ReentrantLock sharedLock = new ReentrantLock(true);
  private Connection sharedConnection;
  private boolean closed;
  private int loginTimeout;

  private SimpleDataSource(String url, Properties properties) {
    this.url = url;
    this.properties = properties;
    this.shared = isMemorySqlite(url);
  }

  /** A data source on a JDBC URL with optional credentials. */
  public static SimpleDataSource of(String url, String user, String password) {
    Properties p = new Properties();
    if (user != null) {
      p.setProperty("user", user);
    }
    if (password != null) {
      p.setProperty("password", password);
    }
    return new SimpleDataSource(url, p);
  }

  /** The JDBC URL. */
  public String url() {
    return url;
  }

  private static boolean isMemorySqlite(String url) {
    if (!url.startsWith("jdbc:sqlite:")) {
      return false;
    }
    String rest = url.substring("jdbc:sqlite:".length());
    return rest.isEmpty() || rest.startsWith(":memory:") || rest.contains("mode=memory");
  }

  @Override
  public Connection getConnection() throws SQLException {
    if (shared) {
      sharedLock.lock();
      try {
        synchronized (this) {
          if (closed) {
            throw new SQLException("the data source is closed");
          }
          if (sharedConnection == null || sharedConnection.isClosed()) {
            sharedConnection = DriverManager.getConnection(url, properties);
          }
          return wrap(sharedConnection, true);
        }
      } catch (SQLException | RuntimeException e) {
        sharedLock.unlock();
        throw e;
      }
    }
    synchronized (this) {
      if (closed) {
        throw new SQLException("the data source is closed");
      }
      while (!idle.isEmpty()) {
        Connection c = idle.pop();
        if (!c.isClosed()) {
          return wrap(c, false);
        }
      }
    }
    return wrap(DriverManager.getConnection(url, properties), false);
  }

  @Override
  public Connection getConnection(String username, String password) throws SQLException {
    Properties p = new Properties();
    p.putAll(properties);
    if (username != null) {
      p.setProperty("user", username);
    }
    if (password != null) {
      p.setProperty("password", password);
    }
    return DriverManager.getConnection(url, p);
  }

  private void giveBack(Connection c, boolean isShared) {
    try {
      if (!c.isClosed()) {
        if (!c.getAutoCommit()) {
          c.rollback();
          c.setAutoCommit(true);
        }
      }
    } catch (SQLException e) {
      closeQuietly(c);
    }
    if (isShared) {
      sharedLock.unlock();
      return;
    }
    synchronized (this) {
      try {
        if (!closed && !c.isClosed() && idle.size() < MAX_IDLE) {
          idle.push(c);
          return;
        }
      } catch (SQLException e) {
        // closed below
      }
    }
    closeQuietly(c);
  }

  private static void closeQuietly(Connection c) {
    try {
      c.close();
    } catch (SQLException e) {
      // nothing to do
    }
  }

  private Connection wrap(Connection real, boolean isShared) {
    InvocationHandler handler =
        new InvocationHandler() {
          private boolean released;

          @Override
          public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.equals("close")) {
              if (!released) {
                released = true;
                giveBack(real, isShared);
              }
              return null;
            }
            if (name.equals("isClosed")) {
              return released || real.isClosed();
            }
            if (released) {
              throw new SQLException("the connection was closed");
            }
            if (name.equals("unwrap") && args != null && args[0] instanceof Class<?> k) {
              if (k.isInstance(proxy)) {
                return proxy;
              }
            }
            try {
              return method.invoke(real, args);
            } catch (InvocationTargetException e) {
              throw e.getCause();
            }
          }
        };
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
  }

  /** Close the idle (and shared) connections; borrowed ones close when given back. */
  @Override
  public synchronized void close() {
    closed = true;
    while (!idle.isEmpty()) {
      closeQuietly(idle.pop());
    }
    if (sharedConnection != null) {
      closeQuietly(sharedConnection);
      sharedConnection = null;
    }
  }

  @Override
  public PrintWriter getLogWriter() {
    return null;
  }

  @Override
  public void setLogWriter(PrintWriter out) {}

  @Override
  public void setLoginTimeout(int seconds) {
    loginTimeout = seconds;
  }

  @Override
  public int getLoginTimeout() {
    return loginTimeout;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }

  @Override
  public <T> T unwrap(Class<T> iface) throws SQLException {
    if (iface.isInstance(this)) {
      return iface.cast(this);
    }
    throw new SQLException("not a wrapper of " + iface.getName());
  }

  @Override
  public boolean isWrapperFor(Class<?> iface) {
    return iface.isInstance(this);
  }
}
