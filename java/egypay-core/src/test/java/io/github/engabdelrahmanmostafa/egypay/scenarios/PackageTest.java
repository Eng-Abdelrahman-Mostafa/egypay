package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.engabdelrahmanmostafa.egypay.Commands;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.EgypayPackage;
import io.github.engabdelrahmanmostafa.egypay.EventDispatcher;
import io.github.engabdelrahmanmostafa.egypay.JobDispatcher;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.Tenancy;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * egypay installed in an application (its database, HTTP routes, events, queue and commands): the
 * framework-neutral routes served by the JDK's own HTTP server, as a web framework would.
 */
class PackageTest {
  /** Runs queued webhook processing at once, like a synchronous queue connection. */
  static final class SyncQueue implements JobDispatcher {
    Egypay e;

    @Override
    public void dispatchWebhook(Ctx ctx, ProcessWebhook job, String queue) {
      job.run(e, ctx);
    }
  }

  /** Counts the PaymentSucceeded events the application's listener received. */
  static final class SuccessListener implements EventDispatcher {
    int succeeded;

    @Override
    public synchronized void dispatch(EgypayEvent event, Ctx ctx) {
      if (event instanceof PaymentSucceeded) {
        succeeded++;
      }
    }
  }

  record App(EgypayPackage pkg, Egypay e, TestDatabases.FreshDatabase db, String url) {}

  private final List<Runnable> closers = new ArrayList<>();
  private final HttpClient http = HttpClient.newHttpClient();

  @AfterEach
  void close() {
    for (int i = closers.size() - 1; i >= 0; i--) {
      closers.get(i).run();
    }
    closers.clear();
  }

  /** An application on a fresh SQLite database, migrated, with egypay's routes served over HTTP. */
  App newApp(Map<String, String> extraEnv, Consumer<EgypayPackage.Builder> options) {
    TestDatabases.FreshDatabase db = TestDatabases.fresh(Engine.SQLITE);
    closers.add(db::close);
    EgypayPackage.Builder builder =
        EgypayPackage.builder()
            .env(Helpers.mergeEnv(EgypayTest.env(), extraEnv))
            .database(db.database());
    options.accept(builder);
    EgypayPackage pkg = builder.build();
    pkg.migrate();
    HttpServer server;
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext(
        "/",
        exchange -> {
          byte[] body;
          try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
          }
          Map<String, String> headers = new LinkedHashMap<>();
          exchange
              .getRequestHeaders()
              .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
          URI uri = exchange.getRequestURI();
          Routes.Response response =
              pkg.serve(
                  new Routes.Request(
                      exchange.getRequestMethod(),
                      uri.getRawPath(),
                      uri.getRawQuery(),
                      headers,
                      body));
          response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
          byte[] out = response.body();
          exchange.sendResponseHeaders(response.status(), out.length == 0 ? -1 : out.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
          }
        });
    server.start();
    closers.add(() -> server.stop(0));
    return new App(pkg, pkg.egypay(), db, "http://127.0.0.1:" + server.getAddress().getPort());
  }

  HttpResponse<String> send(HttpRequest request) {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  void postSigned(App app, String path, IncomingRequest request) {
    String sig = request.header(FakeGateway.SIGNATURE_HEADER);
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(URI.create(app.url() + path))
                .header("content-type", "application/json")
                .header(FakeGateway.SIGNATURE_HEADER, sig == null ? "" : sig)
                .POST(HttpRequest.BodyPublishers.ofByteArray(request.body()))
                .build());
    assertEquals(200, response.statusCode(), response.body());
  }

  static Json.Obj tenantData(String secret) {
    return Json.obj("default", "fake", "drivers", Json.obj("fake", Json.obj("secret", secret)));
  }

  @Test
  void runsTenantsReturnsListenersAndTheQueue() {
    SuccessListener listener = new SuccessListener();
    SyncQueue queue = new SyncQueue();
    App app =
        newApp(
            Helpers.vars("EGYPAY_WEBHOOK_QUEUE", "true"),
            b ->
                b.tenancy(new StaticTenants().put("acme", tenantData("acme-secret")))
                    .events(listener)
                    .queue(queue)
                    .configure(e -> queue.e = e));
    Ctx ctx = Ctx.BACKGROUND;
    Egypay e = app.e();
    FakeGateway provider = e.fake("fake");
    assertTrue(e.config().webhook.queue, "EGYPAY_WEBHOOK_QUEUE was not read");

    // A tenant's webhook on the raw route with the optional tenant segment, processed through the
    // (sync) queue, reaching the application's listener.
    Ctx acme = Tenancy.withTenant(ctx, "acme");
    StartedPayment started = e.payments().checkout("", CheckoutRequest.of(egp(4100)), acme);
    String reference = started.payment().reference();
    Json.Obj payload =
        Json.obj(
            "event_id",
            "evt_" + reference,
            "reference",
            reference,
            "status",
            "paid",
            "amount_minor",
            4100,
            "currency",
            "EGP");
    postSigned(app, "/egypay/webhooks/fake/acme", FakeGateway.webhook("acme-secret", payload));
    assertEquals(Status.PAID, e.payments().findOrFail(reference, acme).status());
    assertEquals(1, listener.succeeded);
    HttpResponse<String> nobody =
        send(
            HttpRequest.newBuilder(URI.create(app.url() + "/egypay/webhooks/fake/nobody"))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build());
    assertEquals(404, nobody.statusCode());

    // The return page inquires and redirects.
    StartedPayment central = e.payments().checkout("", CheckoutRequest.of(egp(900)), ctx);
    provider.setStatus(central.payment().reference(), Status.PAID);
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(
                    URI.create(
                        app.url()
                            + "/egypay/return/fake?reference="
                            + central.payment().reference()))
                .GET()
                .build());
    assertEquals(303, response.statusCode());
    assertEquals(
        "/paid?reference=" + central.payment().reference() + "&status=paid",
        response.headers().firstValue("location").orElse(""));
    assertEquals(2, listener.succeeded);
  }

  @Test
  void installsRoutesCommandsAndMigrations() {
    App app = newApp(Map.of(), b -> {});
    Ctx ctx = Ctx.BACKGROUND;
    Egypay e = app.e();
    e.fake("fake");
    StartedPayment started = e.payments().checkout("", CheckoutRequest.of(egp(7000)), ctx);
    String reference = started.payment().reference();
    assertEquals("fake", started.checkout().provider());
    postSigned(app, "/egypay/webhooks/fake", FakeGateway.paidWebhook(reference, egp(7000)));
    assertEquals(Status.PAID, e.payments().findOrFail(reference, ctx).status());
    HttpResponse<String> status =
        send(
            HttpRequest.newBuilder(URI.create(app.url() + "/egypay/transactions/" + reference))
                .header("accept", "application/json")
                .GET()
                .build());
    assertEquals(200, status.statusCode());
    assertEquals(1, app.db().database().table(Store.RECEIPTS).count());
    expectCommand(app, ctx, "egypay:drivers", "fake");
    expectCommand(app, ctx, "egypay:reconcile --older-than 1", "central: 0 checked");
    expectCommand(app, ctx, "egypay:outbox", "central: 0 pending");
    expectCommand(app, ctx, "egypay:webhooks:retry", "central: 0 retried");
  }

  @Test
  void routesCanBeSwitchedOff() {
    App app = newApp(Helpers.vars("EGYPAY_ROUTES", "false"), b -> {});
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(URI.create(app.url() + "/egypay/transactions/x")).GET().build());
    assertEquals(404, response.statusCode());
  }

  static void expectCommand(App app, Ctx ctx, String line, String contains) {
    Commands.Result result = app.pkg().command(line, ctx);
    assertEquals(0, result.exitCode(), result.output());
    assertTrue(result.output().contains(contains), result.output());
  }
}
