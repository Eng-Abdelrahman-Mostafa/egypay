package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure.app.FormGateway;
import io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure.app.TestApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** The starter in a running Spring MVC application with Spring Security, on SQLite. */
@SpringBootTest(
    classes = TestApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "egypay.default=fake",
      "egypay.fake.secret=" + StarterWebTest.SECRET,
      "egypay.drivers=" + FormGateway.NAME,
      "egypay.status-route=true",
      "egypay.routing-admin-routes=true",
      "egypay.outbox.interval=200ms",
      "egypay.outbox.older-than=0s",
      "spring.datasource.hikari.maximum-pool-size=4"
    })
class StarterWebTest {
  static final String SECRET = "spring-fake-secret";

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add(
        "spring.datasource.url",
        () -> "jdbc:sqlite:target/egypay-starter-" + UUID.randomUUID() + ".db");
  }

  @LocalServerPort int port;
  @Autowired Egypay egypay;
  @Autowired Payments payments;
  @Autowired Database database;
  @Autowired TestApplication.Events events;
  @Autowired EgypayHealthIndicator health;
  @Autowired OutboxScheduler outbox;
  @Autowired TransactionTemplate transactions;

  private final HttpClient http = HttpClient.newHttpClient();

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return http.send(
        request.timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private URI url(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  private String start(String provider) {
    StartedPayment started = payments.checkout(provider, new CheckoutRequest(Money.egp(10000)));
    assertEquals(Status.PENDING, started.payment().status());
    return started.payment().reference();
  }

  private static byte[] paidJson(String reference) {
    return JsonCodec.encodeBytes(
        Json.obj(
            "event_id",
            "evt_" + reference,
            "reference",
            reference,
            "transaction_id",
            "txn_" + reference,
            "status",
            "paid",
            "amount_minor",
            10000,
            "currency",
            "EGP"));
  }

  private HttpResponse<String> postJsonWebhook(byte[] body, String signature) throws Exception {
    return send(
        HttpRequest.newBuilder(url("/egypay/webhooks/fake"))
            .header("content-type", "application/json")
            .header("x-egypay-fake-signature", signature)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  private static String fakeSignature(byte[] body) {
    return Signatures.hmacSha256Hex(SECRET.getBytes(StandardCharsets.UTF_8), body);
  }

  private void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
    long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > until) {
        throw new AssertionError("timed out");
      }
      Thread.sleep(50);
    }
  }

  @Test
  void beansAreConfigured() {
    assertNotNull(egypay.database());
    assertEquals("fake", egypay.config().defaultGateway);
    assertTrue(egypay.has(FormGateway.NAME));
    assertTrue(outbox.isRunning());
  }

  @Test
  void signedJsonWebhookSettlesOnceAndPublishesOneEvent() throws Exception {
    String reference = start("fake");
    byte[] body = paidJson(reference);
    HttpResponse<String> first = postJsonWebhook(body, fakeSignature(body));
    assertEquals(200, first.statusCode(), first.body());
    assertEquals(Status.PAID, payments.find(reference).status());
    HttpResponse<String> again = postJsonWebhook(body, fakeSignature(body));
    assertEquals(200, again.statusCode(), again.body());
    assertEquals(1, events.succeeded(reference));
  }

  @Test
  void signedFormWebhookIsVerifiedOverTheRawBody() throws Exception {
    String reference = start(FormGateway.NAME);
    // Keys out of order and an encoded value: a re-encoded form would not match the signature.
    byte[] body =
        ("status=paid&reference="
                + reference
                + "&note=a%2Bb+c&amount_minor=10000&event_id=evt_form_"
                + reference
                + "&transaction_id=txn_"
                + reference)
            .getBytes(StandardCharsets.UTF_8);
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(url("/egypay/webhooks/" + FormGateway.NAME))
                .header("content-type", "application/x-www-form-urlencoded")
                .header(FormGateway.HEADER, FormGateway.sign(body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(Status.PAID, payments.find(reference).status());
    assertEquals(1, events.succeeded(reference));
  }

  @Test
  void tamperedWebhookIsRejected() throws Exception {
    String reference = start("fake");
    byte[] body = paidJson(reference);
    String signature = fakeSignature(body);
    byte[] tampered = new String(body, StandardCharsets.UTF_8).replace("10000", "1").getBytes();
    HttpResponse<String> response = postJsonWebhook(tampered, signature);
    assertTrue(response.statusCode() >= 400 && response.statusCode() < 500, response.body());
    assertEquals(Status.PENDING, payments.find(reference).status());
    assertEquals(0, events.succeeded(reference));
  }

  @Test
  void statusRouteAnswersWithoutAuthentication() throws Exception {
    String reference = start("fake");
    HttpResponse<String> response =
        send(HttpRequest.newBuilder(url("/egypay/transactions/" + reference)).GET());
    assertEquals(200, response.statusCode(), response.body());
    assertTrue(response.body().contains(reference));
  }

  private static String basic(String user) {
    return "Basic "
        + Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void routingAdminRoutesNeedTheAdminAuthority() throws Exception {
    URI rules = url("/egypay/routing/rules");
    assertEquals(401, send(HttpRequest.newBuilder(rules).GET()).statusCode());
    assertEquals(
        403,
        send(HttpRequest.newBuilder(rules).header("authorization", basic("user")).GET())
            .statusCode());
    HttpResponse<String> admin =
        send(HttpRequest.newBuilder(rules).header("authorization", basic("admin")).GET());
    assertEquals(200, admin.statusCode(), admin.body());
  }

  @Test
  void healthIsUp() {
    assertEquals(
        org.springframework.boot.health.contributor.Status.UP, health.health().getStatus());
  }

  @Test
  void outboxScheduleRedeliversAFailedEvent() throws Exception {
    String reference = start("fake");
    events.failNext.set(true);
    byte[] body = paidJson(reference);
    assertEquals(200, postJsonWebhook(body, fakeSignature(body)).statusCode());
    assertEquals(Status.PAID, payments.find(reference).status());
    // The scheduler counts the delivery once its run returns, just after the listener saw it.
    waitFor(() -> events.succeeded(reference) == 1 && outbox.delivered() >= 1);
    assertEquals(1, events.succeeded(reference));
  }

  @Test
  void egypayJoinsSpringTransactions() {
    String rolledBack = start("fake");
    try {
      transactions.executeWithoutResult(
          status -> {
            payments.mark(rolledBack, Status.PAID, "manual", Ctx.BACKGROUND);
            throw new IllegalStateException("roll back");
          });
    } catch (IllegalStateException expected) {
      // the application's transaction rolled back, egypay's write with it
    }
    assertEquals(Status.PENDING, payments.find(rolledBack).status());
    assertEquals(0, events.succeeded(rolledBack));

    String committed = start("fake");
    transactions.executeWithoutResult(
        status -> {
          payments.mark(committed, Status.PAID, "manual", Ctx.BACKGROUND);
          // The event waits for Spring's commit.
          assertEquals(0, events.succeeded(committed));
        });
    assertEquals(Status.PAID, payments.find(committed).status());
    assertEquals(1, events.succeeded(committed));
  }

  @Test
  void providerCallsAreRefusedInsideASpringTransaction() {
    EgypayException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            EgypayException.class,
            () ->
                transactions.executeWithoutResult(
                    status -> payments.checkout("fake", new CheckoutRequest(Money.egp(500)))));
    assertNotNull(error.getMessage());
  }
}
