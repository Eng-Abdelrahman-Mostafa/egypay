package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure.app;

import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderMethod;
import io.github.engabdelrahmanmostafa.egypay.gateway.QueryPair;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookAck;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A test gateway whose webhooks are URL-encoded forms signed (HMAC-SHA256) over the raw body, like
 * several real providers': it proves the body reaches egypay byte for byte. Everything else is the
 * fake driver's.
 */
public final class FormGateway implements Gateway {
  public static final String NAME = "formfake";
  public static final String SECRET = "form-secret";
  public static final String HEADER = "x-form-signature";

  private final FakeGateway fake = new FakeGateway();

  public static String sign(byte[] body) {
    return Signatures.hmacSha256Hex(SECRET.getBytes(StandardCharsets.UTF_8), body);
  }

  private static DriverConfig fakeConfig(DriverConfig config) {
    DriverConfig c = FakeGateway.config();
    c.name(config.name());
    return c;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(List.of(), List.of(), List.of());
  }

  @Override
  public Capabilities capabilities() {
    return fake.capabilities();
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    return fake.checkout(ctx, fakeConfig(config), request);
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return fake.inquire(ctx, fakeConfig(config), payment);
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    return fake.refund(ctx, fakeConfig(config), payment, request);
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return fake.voidPayment(ctx, fakeConfig(config), payment);
  }

  @Override
  public OperationResult capture(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) {
    return fake.capture(ctx, fakeConfig(config), payment, amount);
  }

  @Override
  public OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return fake.cancel(ctx, fakeConfig(config), payment);
  }

  @Override
  public Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) {
    return fake.chargeSaved(ctx, fakeConfig(config), request, card);
  }

  @Override
  public Inquiry complete(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return fake.complete(ctx, fakeConfig(config), payment);
  }

  @Override
  public List<ProviderMethod> providerMethods(Ctx ctx, DriverConfig config, Money amount) {
    return fake.providerMethods(ctx, fakeConfig(config), amount);
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String received = request.header(HEADER);
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    if (!Signatures.hexEq(sign(request.body()), received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    Map<String, String> form = new HashMap<>();
    for (QueryPair p : request.form()) {
      form.putIfAbsent(p.name(), p.value());
    }
    Status status = Status.parse(form.get("status"));
    WebhookEvent event =
        new WebhookEvent(config.name(), status, status.wire(), form.get("event_id"));
    event.reference(form.get("reference"));
    event.providerReference("fake_" + form.get("reference"));
    event.transactionId(form.get("transaction_id"));
    event.amount(new Money(Long.parseLong(form.get("amount_minor")), "EGP"));
    return event;
  }

  @Override
  public boolean claimsWebhook(IncomingRequest request) {
    return request.header(HEADER) != null;
  }

  @Override
  public long webhookTolerance() {
    return 0;
  }

  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return fake.verifyReturn(ctx, fakeConfig(config), request);
  }

  @Override
  public WebhookAck webhookAck() {
    return fake.webhookAck();
  }
}
