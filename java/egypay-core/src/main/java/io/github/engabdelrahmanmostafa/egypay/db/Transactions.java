package io.github.engabdelrahmanmostafa.egypay.db;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * Whether the current thread runs inside a database transaction: egypay's own (tracked by {@link
 * Database}) or one an integration reports through a probe (the Spring starter registers one over
 * Spring's transaction synchronization). A provider call made inside either is refused (R52).
 */
public final class Transactions {
  private Transactions() {}

  private static final List<BooleanSupplier> PROBES = new CopyOnWriteArrayList<>();

  /** Register a probe that reports an application transaction on the current thread. */
  public static void addProbe(BooleanSupplier probe) {
    PROBES.add(probe);
  }

  /** Remove a probe. */
  public static void removeProbe(BooleanSupplier probe) {
    PROBES.remove(probe);
  }

  /** Whether the current thread runs inside a database transaction (egypay's or a bound one). */
  public static boolean inTransaction() {
    if (TxFrame.current() != null) {
      return true;
    }
    for (BooleanSupplier p : PROBES) {
      if (p.getAsBoolean()) {
        return true;
      }
    }
    return false;
  }
}
