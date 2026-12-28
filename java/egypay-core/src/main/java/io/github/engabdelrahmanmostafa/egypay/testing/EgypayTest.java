package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Logger;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Test helpers for code that takes payments with egypay: a {@link Harness} (a manager on a migrated
 * database with the fake driver as the default gateway, an event recorder and a controllable
 * clock), the test environment and the engines to run on.
 */
public final class EgypayTest {
  private EgypayTest() {}

  /** When a harness's clock starts: 2026-01-15T10:00:00Z. */
  public static final Instant START = Instant.parse("2026-01-15T10:00:00Z");

  /** A test body taking a harness. */
  @FunctionalInterface
  public interface HarnessTest {
    void run(Harness h) throws Exception;
  }

  /**
   * The test environment: the application at https://shop.test, the fake driver as the default
   * gateway with its test secret, the status route on and the return pages /paid, /failed and
   * /pending.
   */
  public static Map<String, String> env() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("APP_URL", "https://shop.test");
    env.put("EGYPAY_DEFAULT", "fake");
    env.put("EGYPAY_FAKE_SECRET", FakeGateway.TEST_SECRET);
    env.put("EGYPAY_STATUS_ROUTE", "true");
    env.put("EGYPAY_RETURN_SUCCESS_URL", "/paid");
    env.put("EGYPAY_RETURN_FAILURE_URL", "/failed");
    env.put("EGYPAY_RETURN_PENDING_URL", "/pending");
    return env;
  }

  /** The test configuration (env()) with extra variables on top. */
  @SafeVarargs
  public static Config config(Map<String, String>... extra) {
    Map<String, String> vars = env();
    for (Map<String, String> e : extra) {
      vars.putAll(e);
    }
    return Config.fromEnv(vars);
  }

  /** A config supplier with extra variables. */
  public static Supplier<Config> configWith(Map<String, String> extra) {
    return () -> config(extra);
  }

  /** Run egypay's migrations on db. */
  public static void migrate(Database db) {
    Migrations.migrate(db, Migrations.allMigrations());
  }

  /** A harness on db (migrated here) with config (config() when null). */
  public static Harness newHarness(Database db, Config c) {
    migrate(db);
    TestClock clock = new TestClock(START);
    Recorder events = new Recorder();
    Egypay e =
        new Egypay(c == null ? config() : c)
            .setDatabase(db)
            .setEvents(events)
            .setLogger(Logger.NOOP);
    return new Harness(db, e, events, clock, clock.context(Ctx.BACKGROUND));
  }

  /** The engines configured here: sqlite always, mysql and postgres when their URL is set. */
  public static List<Engine> configuredEngines() {
    List<Engine> out = new ArrayList<>();
    for (Engine engine : TestDatabases.ENGINES) {
      if (TestDatabases.configured(engine)) {
        out.add(engine);
      }
    }
    return out;
  }

  /**
   * A harness on a fresh database of engine (null when the engine is not configured), with the
   * config c supplies (config() when c is null); close it when done.
   */
  public static Harness fresh(Engine engine, Supplier<Config> c) {
    if (!TestDatabases.configured(engine)) {
      return null;
    }
    TestDatabases.FreshDatabase database = TestDatabases.fresh(engine);
    Harness h;
    try {
      h = newHarness(database.database(), c == null ? null : c.get());
    } catch (RuntimeException e) {
      database.close();
      throw e;
    }
    h.engine = engine;
    h.onClose(database::close);
    return h;
  }

  /** fresh(engine, config()). */
  public static Harness fresh(Engine engine) {
    return fresh(engine, null);
  }

  /**
   * Run fn once per configured engine, each on a fresh migrated database. A failure names the
   * engine.
   */
  public static void engines(Supplier<Config> c, HarnessTest fn) {
    for (Engine engine : configuredEngines()) {
      try (Harness h = fresh(engine, c)) {
        fn.run(h);
      } catch (AssertionError e) {
        throw new AssertionError("[" + engine + "] " + e.getMessage(), e);
      } catch (Exception e) {
        throw new IllegalStateException("[" + engine + "] " + e.getMessage(), e);
      }
    }
  }

  /**
   * The egypay error code of what fn throws ("" when it returns; "foreign: …" for another error).
   */
  public static String code(Runnable fn) {
    try {
      fn.run();
      return "";
    } catch (RuntimeException e) {
      return codeOf(e);
    }
  }

  /** error's egypay error code ("" for null; "foreign: …" for another error). */
  public static String codeOf(Throwable error) {
    if (error == null) {
      return "";
    }
    if (error instanceof EgypayException e) {
      return e.code().wire();
    }
    return "foreign: " + error.getMessage();
  }

  /** What fn throws (fails when it returns). */
  public static RuntimeException rejection(Runnable fn) {
    try {
      fn.run();
    } catch (RuntimeException e) {
      return e;
    }
    throw new AssertionError("expected an error");
  }
}
