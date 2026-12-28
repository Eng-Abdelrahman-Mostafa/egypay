package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Per-call context: the transport provider calls go through, the clock, the provider call timeout,
 * whether retries of read-only calls wait (tests skip the waits), and the database egypay's tables
 * live in for this call. Immutable; every field is optional and {@link #BACKGROUND} is the
 * production default.
 */
public final class Ctx {
  /** The empty context. */
  public static final Ctx BACKGROUND = new Ctx(null, null, null, false, null, Map.of());

  private static volatile Supplier<Instant> appClock;

  private final Transport transport;
  private final Supplier<Instant> clock;
  private final Duration httpTimeout;
  private final boolean noRetryWaits;
  private final Database db;
  private final Map<String, Object> values;

  private Ctx(
      Transport transport,
      Supplier<Instant> clock,
      Duration httpTimeout,
      boolean noRetryWaits,
      Database db,
      Map<String, Object> values) {
    this.transport = transport;
    this.clock = clock;
    this.httpTimeout = httpTimeout;
    this.noRetryWaits = noRetryWaits;
    this.db = db;
    this.values = values;
  }

  /** Install an application clock (frozen time in tests) consulted when a ctx has none. */
  public static void setAppClock(Supplier<Instant> clock) {
    appClock = clock;
  }

  /** The transport, or null for the default one. */
  public Transport transport() {
    return transport;
  }

  /** The clock, or null for the system (or application) clock. */
  public Supplier<Instant> clock() {
    return clock;
  }

  /** The provider call timeout, or null for 30 seconds. */
  public Duration httpTimeout() {
    return httpTimeout;
  }

  public boolean noRetryWaits() {
    return noRetryWaits;
  }

  /** The database egypay's queries run on for this call, or null. */
  public Database db() {
    return db;
  }

  public Ctx withTransport(Transport t) {
    return new Ctx(t, clock, httpTimeout, noRetryWaits, db, values);
  }

  public Ctx withClock(Supplier<Instant> c) {
    return new Ctx(transport, c, httpTimeout, noRetryWaits, db, values);
  }

  /** This context with the clock frozen at an instant. */
  public Ctx withTime(Instant at) {
    return withClock(() -> at);
  }

  public Ctx withHttpTimeout(Duration timeout) {
    return new Ctx(transport, clock, timeout, noRetryWaits, db, values);
  }

  public Ctx withoutRetryWaits() {
    return new Ctx(transport, clock, httpTimeout, true, db, values);
  }

  public Ctx withDatabase(Database database) {
    return new Ctx(transport, clock, httpTimeout, noRetryWaits, database, values);
  }

  /** The current time for this call. */
  /** A value an integration or the manager attached to this call (null when absent). */
  public Object value(String key) {
    return values.get(key);
  }

  /** ctx with key set to value (null removes it). */
  public Ctx withValue(String key, Object value) {
    Map<String, Object> next = new HashMap<>(values);
    if (value == null) {
      next.remove(key);
    } else {
      next.put(key, value);
    }
    return new Ctx(transport, clock, httpTimeout, noRetryWaits, db, Map.copyOf(next));
  }

  public Instant now() {
    if (clock != null) {
      return clock.get();
    }
    Supplier<Instant> app = appClock;
    if (app != null) {
      Instant t = app.get();
      if (t != null) {
        return t;
      }
    }
    return Instant.now();
  }

  /** The current time in Unix seconds. */
  public long unixNow() {
    return now().getEpochSecond();
  }
}
