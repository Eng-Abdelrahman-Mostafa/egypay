package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.QueryPair;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.settings.Cipher;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.WebhookReceipt;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Helpers shared by the scenario tests (the node and Go suites' shared functions). */
final class Helpers {
  private Helpers() {}

  /** The engine source of the parameterized scenario tests. */
  static final String ENGINES = "io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers#engines";

  /** The configured engines: sqlite always, mysql and postgres when their URL is set. */
  static Stream<Engine> engines() {
    return EgypayTest.configuredEngines().stream();
  }

  /** A harness on a fresh database of engine with the test config. */
  static Harness harness(Engine engine) {
    return EgypayTest.fresh(engine, null);
  }

  /** A harness on a fresh database of engine with the config c supplies. */
  static Harness harness(Engine engine, Supplier<Config> c) {
    return EgypayTest.fresh(engine, c);
  }

  /** A harness on a fresh database of engine with the test config plus extra variables. */
  static Harness harness(Engine engine, Map<String, String> extra) {
    return EgypayTest.fresh(engine, EgypayTest.configWith(extra));
  }

  /** Check fn throws an egypay error with code expected. */
  static void expectCode(String expected, Runnable fn) {
    assertEquals(expected, EgypayTest.code(fn));
  }

  static Money egp(long minor) {
    return Money.egp(minor);
  }

  /** minor cents of USD. */
  static Money usd(long minor) {
    return Money.of(minor, "USD");
  }

  static RefundRequest refundOf(long minor, String reference) {
    return new RefundRequest(egp(minor), null, reference.isEmpty() ? null : reference);
  }

  /** A checked out payment settled by an inquiry that reports paid. */
  static PaymentTransaction paidPayment(Harness h, long minor) {
    var started = h.checkout(minor);
    h.fake.setStatus(started.payment().reference(), Status.PAID);
    PaymentTransaction payment = h.payments().sync(started.payment().reference(), h.context);
    assertEquals(Status.PAID, payment.status());
    return payment;
  }

  static PaymentTransaction find(Harness h, String reference) {
    return h.payments().findOrFail(reference, h.context);
  }

  static Map<String, String> mergeEnv(Map<String, String> base, Map<String, String> extra) {
    Map<String, String> out = new LinkedHashMap<>(base);
    out.putAll(extra);
    return out;
  }

  /**
   * The routing area setup: fake (default), backup and spare, all on the fake driver with the test
   * secret, routed in that order.
   */
  static Map<String, String> routingEnv() {
    Map<String, String> extra = new LinkedHashMap<>();
    extra.put("EGYPAY_DRIVERS", "backup,spare");
    extra.put("EGYPAY_BACKUP_DRIVER", "fake");
    extra.put("EGYPAY_BACKUP_SECRET", FakeGateway.TEST_SECRET);
    extra.put("EGYPAY_BACKUP_LABEL", "Backup cards");
    extra.put("EGYPAY_BACKUP_LOGO", "backup");
    extra.put("EGYPAY_SPARE_DRIVER", "fake");
    extra.put("EGYPAY_SPARE_SECRET", FakeGateway.TEST_SECRET);
    extra.put("EGYPAY_ROUTE", "fake,backup,spare");
    return mergeEnv(EgypayTest.env(), extra);
  }

  static Config routingArea() {
    return Config.fromEnv(routingEnv());
  }

  static final String PIPELINE_REFERENCE = "pay_fixture";

  /** A response's status and body text. */
  record Answer(int code, String body) {}

  /** Post a provider's webhook (its query, headers and body) to the driver's route. */
  static Answer postWebhook(Harness h, String driver, IncomingRequest request) {
    String path = "/egypay/webhooks/" + driver;
    if (!request.query().isEmpty()) {
      // url.Values.Encode sorts by key.
      List<QueryPair> pairs = new ArrayList<>(request.query());
      pairs.sort(Comparator.comparing(QueryPair::name));
      List<String> parts = new ArrayList<>();
      for (QueryPair p : pairs) {
        parts.add(
            URLEncoder.encode(p.name(), StandardCharsets.UTF_8)
                + "="
                + URLEncoder.encode(p.value(), StandardCharsets.UTF_8));
      }
      path += "?" + String.join("&", parts);
    }
    Routes.Response response = h.post(path, request);
    return new Answer(response.status(), response.bodyText());
  }

  /** The test checkout of the pipeline scenarios: 10000 EGP with reference pay_fixture. */
  static CheckoutRequest pipelineRequest() {
    return CheckoutRequest.of(egp(10000))
        .reference(PIPELINE_REFERENCE)
        .customer(
            new Customer()
                .firstName("Test")
                .lastName("Customer")
                .email("customer@example.com")
                .phone("01234567891"));
  }

  /** The config of a pipeline scenario: driver from its test config plus options. */
  static Supplier<Config> pipelineConfig(String driver, Map<String, String> options) {
    return () -> EgypayTest.config(TestConfigs.testEnv(driver, options));
  }

  /**
   * Check out 10000 EGP on driver against its fixtures, then post the signed paid webhook twice:
   * the payment is paid, and stays paid.
   */
  static void settles(Engine engine, String driver, Map<String, String> options) {
    try (Harness h = harness(engine, pipelineConfig(driver, options))) {
      h.context = h.context.withTransport(FakeProvider.forDriver(driver));
      startPipeline(h, driver);
      String folder = driver.equals("paymob_legacy") ? "paymob" : driver;
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              signingConfig(driver, options), FakeProvider.fixture(folder + "/webhook_paid.json"));
      for (int attempt = 0; attempt < 2; attempt++) {
        Answer answer = postWebhook(h, driver, webhook);
        if (answer.code() < 200 || answer.code() > 299) {
          List<String> errors = new ArrayList<>();
          for (WebhookReceipt r : h.receipts()) {
            if (r.lastError() != null) {
              errors.add(r.lastError());
            }
          }
          fail(
              "webhook "
                  + attempt
                  + " answered "
                  + answer.code()
                  + " "
                  + answer.body()
                  + "; receipt errors "
                  + errors);
        }
        assertEquals(Status.PAID, find(h, PIPELINE_REFERENCE).status(), "after webhook " + attempt);
      }
    }
  }

  /** Check out 10000 EGP on driver with reference pay_fixture. */
  static String startPipeline(Harness h, String driver) {
    var started = h.payments().checkout(driver, pipelineRequest(), h.context);
    assertEquals(Status.PENDING, started.payment().status());
    return started.payment().reference();
  }

  static DriverConfig signingConfig(String driver, Map<String, String> options) {
    DriverConfig c = TestConfigs.testConfig(driver);
    if (options != null) {
      options.forEach(c::option);
    }
    return c;
  }

  static void expect2xx(int code, String body, String what) {
    if (code < 200 || code > 299) {
      fail(what + " answered " + code + " " + body);
    }
  }

  /** The history rows that moved payment id to paid from another status. */
  static long paidTransitions(Harness h, long id) {
    return h.db
        .table(Store.EVENTS)
        .where("payment_transaction_id", id)
        .where("to_status", "paid")
        .where(q -> q.whereNull("from_status").orWhere("from_status", "<>", "paid"))
        .count();
  }

  static long statusChangedRows(Harness h, long id) {
    return h.db
        .table(Store.OUTBOX)
        .where("payment_transaction_id", id)
        .where("kind", "status_changed")
        .count();
  }

  /** Run n tasks at once and wait for them; the first failure is rethrown. */
  static void parallel(int n, IntConsumer task) {
    ExecutorService pool = Executors.newFixedThreadPool(n);
    try {
      List<CompletableFuture<Void>> futures = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        int index = i;
        futures.add(CompletableFuture.runAsync(() -> task.accept(index), pool));
      }
      for (CompletableFuture<Void> f : futures) {
        try {
          f.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        } catch (ExecutionException e) {
          if (e.getCause() instanceof RuntimeException r) {
            throw r;
          }
          if (e.getCause() instanceof Error err) {
            throw err;
          }
          throw new IllegalStateException(e.getCause());
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /** A recorded fixture's text. */
  static String rawFixture(String path) {
    String dir = System.getProperty("egypay.fixtures");
    try {
      if (dir != null && !dir.isBlank()) {
        Path p = Path.of(dir).resolve(path);
        if (Files.isRegularFile(p)) {
          return Files.readString(p);
        }
      }
      try (InputStream in =
          Helpers.class.getResourceAsStream(
              "/io/github/engabdelrahmanmostafa/egypay/fixtures/" + path)) {
        if (in == null) {
          throw new IllegalStateException("no fixture " + path);
        }
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * A provider answering driver's API with its fixtures, after the answers in first (they win),
   * with edit applied to each fixture's text.
   */
  static FakeProvider providerWith(
      String driver, List<String[]> first, BiFunction<String, String, String> edit) {
    FakeProvider p = new FakeProvider();
    for (String[] answer : first) {
      p.respond(answer[0], answer[1]);
    }
    for (FakeProvider.Fixture f : FakeProvider.FIXTURES) {
      if (f.pattern().isEmpty() || !f.path().startsWith(driver + "/")) {
        continue;
      }
      String body = rawFixture(f.path());
      if (edit != null) {
        body = edit.apply(f.path(), body);
      }
      p.respond(f.pattern(), body);
    }
    return p;
  }

  /** Give the harness's manager a fresh application key for card tokens and payout destinations. */
  static Crypt withAppKey(Harness h) {
    Crypt crypt = Crypt.withCipher(Crypt.generateKey(Cipher.AES_256_CBC), Cipher.AES_256_CBC);
    h.egypay.setEncrypter(crypt);
    return crypt;
  }

  /** How many tasks the race scenarios run at once. */
  static final int RACE_TASKS = 16;

  /**
   * Deliver request to driver RACE_TASKS times at once, one task in four running an inquiry
   * instead; every delivery must answer 200.
   */
  static void raceWebhooks(Harness h, String driver, IncomingRequest request, String reference) {
    int[] statuses = new int[RACE_TASKS];
    parallel(
        RACE_TASKS,
        i -> {
          if (i % 4 == 3) {
            // An inquiry racing the webhooks may fail on a transient lock; the webhooks must
            // still settle exactly once.
            try {
              h.payments().sync(reference, h.context);
            } catch (RuntimeException ignored) {
              // ignored
            }
            statuses[i] = 200;
            return;
          }
          statuses[i] = h.payments().handleWebhook(driver, request, h.context).status();
        });
    for (int i = 0; i < RACE_TASKS; i++) {
      assertEquals(
          200,
          statuses[i],
          driver + ": delivery " + i + " (all: " + Arrays.toString(statuses) + ")");
    }
  }

  /** Check reference is paid with one transition to paid and one status_changed row. */
  static PaymentTransaction paidOnce(Harness h, String reference) {
    PaymentTransaction payment = find(h, reference);
    assertEquals(Status.PAID, payment.status());
    assertEquals(1, paidTransitions(h, payment.id()));
    assertEquals(1, statusChangedRows(h, payment.id()));
    return payment;
  }

  /** A JSON object from alternating keys and values. */
  static Json.Obj obj(Object... kv) {
    return Json.obj(kv);
  }

  /** A map from alternating keys and values. */
  static Map<String, String> vars(String... kv) {
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i + 1 < kv.length; i += 2) {
      out.put(kv[i], kv[i + 1]);
    }
    return out;
  }
}
