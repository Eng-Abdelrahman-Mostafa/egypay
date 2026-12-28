package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.List;

/**
 * A payment provider. Every operation exists on every driver; one the provider has no API for
 * throws unsupported (extend {@link BaseGateway} for those defaults). Drivers are stateless: the
 * resolved config is passed to every call, so one driver serves every tenant.
 */
public interface Gateway {
  String name();

  ConfigKeys configKeys();

  Capabilities capabilities();

  Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request);

  Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment);

  OperationResult refund(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request);

  OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment);

  OperationResult capture(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount);

  OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment);

  Checkout chargeSaved(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card);

  /** Complete a payer-approved payment (PayPal: capture the approved order). */
  Inquiry complete(Ctx ctx, DriverConfig config, PaymentRef payment);

  List<ProviderMethod> providerMethods(Ctx ctx, DriverConfig config, Money amount);

  /** Verify a webhook over the raw request and normalise it; fails closed. */
  WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request);

  /**
   * Verify a webhook with I/O when the driver needs it (PayPal fetches its certificate); by default
   * the same as {@link #parseWebhook}.
   */
  default WebhookEvent verifyWebhook(
      Ctx ctx, DriverConfig config, IncomingRequest request, KeyStore keys) {
    return parseWebhook(ctx, config, request);
  }

  /** A cheap pre-filter for the single callback URL; never a reason to accept. */
  boolean claimsWebhook(IncomingRequest request);

  /** The default maximum age in seconds of a signed timestamp (0: not checked). */
  long webhookTolerance();

  ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request);

  WebhookAck webhookAck();
}
