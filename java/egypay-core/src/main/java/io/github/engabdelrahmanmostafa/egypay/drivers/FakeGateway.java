package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.BaseGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.CurrencyFacts;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Secret;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * An in-memory driver for tests: checkouts redirect to {@code
 * https://fake.egypay.test/checkout/<reference>}, webhooks are signed with HMAC-SHA256 of the body
 * in the {@code x-egypay-fake-signature} header, and every call is recorded so tests can assert on
 * it. Failures can be scripted with {@link #failNext} and {@link #failCheckouts}. The state lives
 * in the instance (a fresh one is empty) and every method reads and updates it under the instance's
 * lock, so concurrent callers see each change whole.
 */
public final class FakeGateway extends BaseGateway {
  /** The header carrying a fake webhook's signature. */
  public static final String SIGNATURE_HEADER = "x-egypay-fake-signature";

  /** The webhook secret of {@link #config()}. */
  public static final String TEST_SECRET = "egypay-fake-webhook-secret";

  /** A refund the fake made. */
  public record Refund(String reference, Money amount) {}

  /** A charge of a saved card. */
  public record SavedCardCharge(String reference, String token) {}

  private final Map<String, Status> statuses = new HashMap<>();
  private final Map<String, Money> amounts = new HashMap<>();
  private final List<CheckoutRequest> checkouts = new ArrayList<>();
  private final List<Refund> refunds = new ArrayList<>();
  private final List<String> voids = new ArrayList<>();
  private final List<String> inquiries = new ArrayList<>();
  private final Map<String, CardToken> cards = new HashMap<>();
  private final List<SavedCardCharge> charges = new ArrayList<>();
  private RuntimeException failNext;
  private RuntimeException failCheckouts;

  public FakeGateway() {
    super("fake");
  }

  /** The registry entry. */
  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("fake", FakeGateway::new);
  }

  /** The fake driver's configuration with the test secret. */
  public static DriverConfig config() {
    return new DriverConfig("fake").credential("secret", TEST_SECRET);
  }

  /** The card token a saving checkout of reference stores. */
  public static String tokenFor(String reference) {
    return "tok_" + reference;
  }

  /** A request carrying payload (JSON) signed with secret. */
  public static IncomingRequest webhook(String secret, Object payload) {
    byte[] body = JsonCodec.encodeBytes(payload);
    String sig = Signatures.hmacSha256Hex(secret.getBytes(StandardCharsets.UTF_8), body);
    return IncomingRequest.post(body)
        .withHeader("content-type", "application/json")
        .withHeader(SIGNATURE_HEADER, sig);
  }

  /** A signed {@code paid} webhook for reference. */
  public static IncomingRequest paidWebhook(String reference, Money amount) {
    return webhook(
        TEST_SECRET,
        Json.obj(
            "event_id",
            "evt_" + reference + "_paid",
            "reference",
            reference,
            "transaction_id",
            "txn_" + reference,
            "status",
            "paid",
            "amount_minor",
            amount.minor(),
            "currency",
            amount.currency()));
  }

  // ------------------------------------------------------------------------------------------
  // Scripting and inspection

  /** Set what inquire reports for reference. */
  public synchronized void setStatus(String reference, Status status) {
    statuses.put(reference, status);
  }

  /** Set the amount inquire reports for reference. */
  public synchronized void setAmount(String reference, Money amount) {
    amounts.put(reference, amount);
  }

  /** Make the next provider call fail with error (null: don't). */
  public synchronized void failNext(RuntimeException error) {
    failNext = error;
  }

  /** Make every checkout fail with error until {@link #clearCheckoutFailures}. */
  public synchronized void failCheckouts(RuntimeException error) {
    failCheckouts = error;
  }

  /** Stop {@link #failCheckouts}. */
  public synchronized void clearCheckoutFailures() {
    failCheckouts = null;
  }

  /** The saved-card charges made. */
  public synchronized List<SavedCardCharge> savedCardCharges() {
    return List.copyOf(charges);
  }

  /** Record a refund as if the fake had made it. */
  public synchronized void recordRefund(String reference, Money amount) {
    refunds.add(new Refund(reference, amount));
  }

  /** The checkout requests made. */
  public synchronized List<CheckoutRequest> checkouts() {
    return List.copyOf(checkouts);
  }

  /** The refunds made. */
  public synchronized List<Refund> refunds() {
    return List.copyOf(refunds);
  }

  /** The references voided. */
  public synchronized List<String> voids() {
    return List.copyOf(voids);
  }

  /** The references inquired. */
  public synchronized List<String> inquiries() {
    return List.copyOf(inquiries);
  }

  private void takeFailure() {
    RuntimeException error = failNext;
    failNext = null;
    if (error != null) {
      throw error;
    }
  }

  // ------------------------------------------------------------------------------------------
  // The driver

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(List.of("secret"), List.of(), List.of("secret"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.CAPTURE,
            Operation.CANCEL,
            Operation.WEBHOOK,
            Operation.RETURN,
            Operation.CHARGE_SAVED_CARD),
        List.of("card", "wallet", "fawry_reference", "kiosk", "bnpl", "meeza"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  /**
   * Record the request and redirect to the fake checkout page (or a reference code for
   * reference-code methods).
   */
  @Override
  public synchronized Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    request.validate();
    if (failCheckouts != null) {
      throw failCheckouts;
    }
    takeFailure();
    checkouts.add(request.copy());
    Json save = request.options().get("save_card");
    if (save instanceof Json.Bool b && b.value()
        || save instanceof Json.Str s && s.value().equals("true")) {
      cards.put(
          request.reference(),
          new CardToken(tokenFor(request.reference())).lastFour("4242").brand("visa"));
    }
    amounts.putIfAbsent(request.reference(), request.amount());
    Action action = Action.redirect("https://fake.egypay.test/checkout/" + request.reference());
    Method method = request.primaryMethod();
    if (method != null && method.isReferenceCode()) {
      String network = method.type().equals("kiosk") ? "kiosk" : "fawry";
      long n = (long) request.reference().getBytes(StandardCharsets.UTF_8).length * 1000 + 7;
      action = Action.referenceCode("9" + String.format("%08d", n), network, null, null);
    }
    return new Checkout(
        config.name(),
        request.reference(),
        "fake_" + request.reference(),
        Status.PENDING,
        action,
        request.amount(),
        request.toJson(),
        Json.obj("id", "fake_" + request.reference()));
  }

  /** Report the scripted status (pending by default), with the fake's refunds applied. */
  @Override
  public synchronized Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    takeFailure();
    inquiries.add(payment.reference());
    Status status = statuses.getOrDefault(payment.reference(), Status.PENDING);
    Money amount = amounts.getOrDefault(payment.reference(), payment.amount());
    long refunded = 0;
    for (Refund r : refunds) {
      if (r.reference().equals(payment.reference())) {
        refunded += r.amount().minor();
      }
    }
    CardToken card = cards.get(payment.reference());
    if (refunded > 0 && status.isPaid()) {
      status = refunded >= amount.minor() ? Status.REFUNDED : Status.PARTIALLY_REFUNDED;
    }
    Inquiry inquiry = new Inquiry(status, status.wire());
    if (status.isPaid() && card != null) {
      inquiry.card(card.copy());
    }
    if (refunded > 0) {
      inquiry.refunded(new Money(refunded, amount.currency()));
    }
    inquiry.reference(payment.reference());
    inquiry.providerReference("fake_" + payment.reference());
    inquiry.transactionId("txn_" + payment.reference());
    inquiry.amount(amount);
    inquiry.raw(Json.obj("status", status.wire()));
    return inquiry;
  }

  /** Charge a token made by a saving checkout (tok_...): the payment is paid at once. */
  @Override
  public synchronized Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) {
    takeFailure();
    if (!card.token().startsWith("tok_")) {
      throw EgypayException.provider(config.name(), 422, "invalid_token", "unknown card token");
    }
    charges.add(new SavedCardCharge(request.reference(), card.token()));
    checkouts.add(request.copy());
    amounts.put(request.reference(), request.amount());
    statuses.put(request.reference(), Status.PAID);
    return new Checkout(
        config.name(),
        request.reference(),
        "fake_" + request.reference(),
        Status.PAID,
        Action.awaitApproval("saved_card", null),
        request.amount(),
        Json.obj("reference", request.reference(), "token", Secret.REDACTED),
        Json.obj("status", "paid"));
  }

  /** Record the refund. */
  @Override
  public synchronized OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    takeFailure();
    recordRefund(payment.reference(), request.amount());
    return new OperationResult(
        OperationStatus.SUCCEEDED,
        "fake_refund_" + request.refundReference(),
        request.amount(),
        Json.obj("refunded", request.amount().minor()));
  }

  /** Record the void. */
  @Override
  public synchronized OperationResult voidPayment(
      Ctx ctx, DriverConfig config, PaymentRef payment) {
    takeFailure();
    voids.add(payment.reference());
    return new OperationResult(
        OperationStatus.SUCCEEDED,
        "fake_void_" + payment.reference(),
        payment.amount(),
        Json.obj("voided", true));
  }

  /** Capture amount. */
  @Override
  public synchronized OperationResult capture(
      Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) {
    takeFailure();
    return new OperationResult(
        OperationStatus.SUCCEEDED,
        "fake_capture_" + payment.reference(),
        amount,
        Json.obj("captured", amount.minor()));
  }

  /** Mark the payment cancelled at the fake. */
  @Override
  public synchronized OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    takeFailure();
    statuses.put(payment.reference(), Status.CANCELLED);
    return new OperationResult(
        OperationStatus.SUCCEEDED, null, payment.amount(), Json.obj("cancelled", true));
  }

  private static String field(Json payload, String key) {
    Json v = JsonText.pointer(payload, "/" + key);
    return v instanceof Json.Str s ? s.value() : null;
  }

  /** Verify the HMAC-SHA256 signature and read the event. */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String secret = config.secret("secret");
    String received = request.header(SIGNATURE_HEADER);
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String expected =
        Signatures.hmacSha256Hex(secret.getBytes(StandardCharsets.UTF_8), request.body());
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    Json payload = request.json(config.name());
    String raw = field(payload, "status");
    if (raw == null) {
      throw EgypayException.decode(config.name(), "`status` is missing");
    }
    Status status = Status.parse(raw);
    String currency = "EGP";
    String code = field(payload, "currency");
    if (code != null) {
      currency = Money.parseCurrency(code);
    }
    String eventId = field(payload, "event_id");
    WebhookEvent event =
        new WebhookEvent(
            config.name(),
            status,
            status.wire(),
            eventId != null ? eventId : Signatures.sha256Hex(request.body()));
    String kind = field(payload, "kind");
    if ("refund".equals(kind)) {
      event.kind("refund");
    } else if ("void".equals(kind)) {
      event.kind("void");
    }
    event.reference(field(payload, "reference"));
    event.transactionId(field(payload, "transaction_id"));
    if (event.reference() != null) {
      event.providerReference("fake_" + event.reference());
    }
    if (JsonText.pointer(payload, "/amount_minor") instanceof Json.Num minor) {
      BigInteger n = minor.asBigInteger().orElse(null);
      if (n != null && n.bitLength() < 64) {
        event.amount(new Money(n.longValue(), currency));
      }
    }
    String token = field(payload, "card_token");
    if (token != null) {
      event.card(
          new CardToken(token)
              .lastFour(field(payload, "card_last_four"))
              .brand(field(payload, "card_brand")));
    }
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }

  /** Read the reference; the fake doesn't sign returns. */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return new ReturnOutcome(request.fields().get("reference"), null, false);
  }
}
