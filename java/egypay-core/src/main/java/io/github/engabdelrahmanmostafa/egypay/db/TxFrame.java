package io.github.engabdelrahmanmostafa.egypay.db;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

/**
 * The transaction a piece of code runs in, per thread: egypay's own transactions enter one, and an
 * application binds its connection with {@link Database#withinTransaction}, so that a provider call
 * made inside either is refused (R52) and outbox deliveries wait for the commit.
 */
public final class TxFrame {
  private static final ThreadLocal<TxFrame> CURRENT = new ThreadLocal<>();

  /** The connection the transaction runs on. */
  public final Connection connection;

  /** The database the transaction belongs to. */
  public final Database database;

  /** True when the application owns the outermost transaction (egypay never commits it). */
  public final boolean foreign;

  /** Callbacks to run after the outermost transaction commits (shared by nested frames). */
  public final List<Runnable> afterCommit;

  /** The enclosing frame, or null. */
  public final TxFrame parent;

  public TxFrame(
      Connection connection,
      Database database,
      boolean foreign,
      List<Runnable> afterCommit,
      TxFrame parent) {
    this.connection = connection;
    this.database = database;
    this.foreign = foreign;
    this.afterCommit = afterCommit == null ? new ArrayList<>() : afterCommit;
    this.parent = parent;
  }

  /** The innermost frame on this thread, or null. */
  public static TxFrame current() {
    return CURRENT.get();
  }

  /** Make a frame current; returns the previous one (restore it with {@link #restore}). */
  public static TxFrame enter(TxFrame frame) {
    TxFrame prev = CURRENT.get();
    CURRENT.set(frame);
    return prev;
  }

  /** Restore the frame {@link #enter} returned. */
  public static void restore(TxFrame previous) {
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }
  }

  /** Run code outside any transaction (event listeners, deliveries after a commit). */
  public static void outside(Runnable fn) {
    TxFrame prev = enter(null);
    try {
      fn.run();
    } finally {
      restore(prev);
    }
  }
}
