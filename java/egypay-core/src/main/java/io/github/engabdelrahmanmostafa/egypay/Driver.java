package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.circuit.Breaker;
import io.github.engabdelrahmanmostafa.egypay.db.Transactions;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.KeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookAck;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import java.util.List;
import java.util.function.Supplier;

/**
 * A gateway with one owner's resolved config. Every provider call goes through it: it refuses to
 * call a provider inside a database transaction and keeps the circuit breaker.
 */
public final class Driver {
  private final Gateway gateway;
  private final DriverConfig config;
  private final String owner;
  private final Breaker breaker;
  private final KeyStore keys;

  public Driver(
      Gateway gateway, DriverConfig config, String owner, Breaker breaker, KeyStore keys) {
    this.gateway = gateway;
    this.config = config;
    this.owner = owner;
    this.breaker = breaker;
    this.keys = keys;
  }

  /** The same driver with another config. */
  public Driver withConfig(DriverConfig c) {
    return new Driver(gateway, c, owner, breaker, keys);
  }

  /** The gateway's name. */
  public String name() {
    return config.name();
  }

  /** The resolved config. */
  public DriverConfig config() {
    return config;
  }

  /** The owner the config was resolved for. */
  public String owner() {
    return owner;
  }

  /** The driver implementation. */
  public Gateway gateway() {
    return gateway;
  }

  /** The driver's capabilities. */
  public Capabilities capabilities() {
    return gateway.capabilities();
  }

  /** Whether the gateway's circuit lets calls through. */
  public boolean circuitClosed(Ctx ctx) {
    return breaker == null || breaker.isClosed(ctx, owner, config.name());
  }

  private void record(Ctx ctx, Throwable error) {
    if (breaker != null) {
      breaker.record(ctx, owner, config.name(), error);
    }
  }

  /**
   * Refuse provider calls inside a database transaction: a slow provider would hold the
   * transaction's locks, and a rolled back transaction would forget what the provider did.
   */
  public void outside() {
    if (Transactions.inTransaction()) {
      throw EgypayException.framework(
          "egypay refused to call provider `" + config.name() + "` inside a database transaction");
    }
  }

  private <T> T recorded(Ctx ctx, Supplier<T> call) {
    T result;
    try {
      result = call.get();
    } catch (RuntimeException e) {
      record(ctx, e);
      throw e;
    }
    record(ctx, null);
    return result;
  }

  /** Start a payment with the provider. */
  public Checkout checkout(CheckoutRequest request, Ctx ctx) {
    request.validate();
    outside();
    if (!circuitClosed(ctx)) {
      throw EgypayException.circuitOpen(config.name());
    }
    return recorded(ctx, () -> gateway.checkout(ctx, config, request));
  }

  /** Charge a saved card. */
  public Checkout chargeSaved(CheckoutRequest request, CardToken card, Ctx ctx) {
    request.validate();
    outside();
    if (!circuitClosed(ctx)) {
      throw EgypayException.circuitOpen(config.name());
    }
    return recorded(ctx, () -> gateway.chargeSaved(ctx, config, request, card));
  }

  /** Ask the provider to complete a payment that needs it. */
  public Inquiry complete(PaymentRef payment, Ctx ctx) {
    outside();
    return gateway.complete(ctx, config, payment);
  }

  /** Ask the provider for a payment's state. */
  public Inquiry inquire(PaymentRef payment, Ctx ctx) {
    outside();
    return recorded(ctx, () -> gateway.inquire(ctx, config, payment));
  }

  /** Refund (part of) a payment. */
  public OperationResult refund(PaymentRef payment, RefundRequest request, Ctx ctx) {
    if (request.amount().minor() <= 0
        || !request.amount().currency().equals(payment.amount().currency())) {
      throw EgypayException.invalidRequest(
          "cannot refund " + request.amount() + " of a " + payment.amount() + " payment");
    }
    outside();
    return gateway.refund(ctx, config, payment, request);
  }

  /** Void a payment. */
  public OperationResult voidPayment(PaymentRef payment, Ctx ctx) {
    outside();
    return gateway.voidPayment(ctx, config, payment);
  }

  /** Capture an authorized payment. */
  public OperationResult capture(PaymentRef payment, Money amount, Ctx ctx) {
    outside();
    return gateway.capture(ctx, config, payment, amount);
  }

  /** Cancel an open payment. */
  public OperationResult cancel(PaymentRef payment, Ctx ctx) {
    outside();
    return gateway.cancel(ctx, config, payment);
  }

  /** Verify a webhook's signature and parse it. */
  public WebhookEvent verifyWebhook(IncomingRequest request, Ctx ctx) {
    return gateway.verifyWebhook(ctx, config, request, keys);
  }

  /** Whether the request looks like this provider's webhook. */
  public boolean claimsWebhook(IncomingRequest request) {
    return gateway.claimsWebhook(request);
  }

  /**
   * The replay window in seconds: the gateway's webhook_tolerance option, else global when set,
   * else the driver's own.
   */
  public long webhookTolerance(long global) {
    String v = config.get("webhook_tolerance");
    if (v != null && !v.isEmpty() && v.chars().allMatch(c -> c >= '0' && c <= '9')) {
      return Long.parseLong(v);
    }
    if (global > 0) {
      return global;
    }
    return gateway.webhookTolerance();
  }

  /** Verify a return redirect. */
  public ReturnOutcome verifyReturn(IncomingRequest request, Ctx ctx) {
    return gateway.verifyReturn(ctx, config, request);
  }

  /** What the provider expects back from a webhook. */
  public WebhookAck webhookAck() {
    return gateway.webhookAck();
  }

  /**
   * Check that a gateway may take a checkout: enabled, configured, offering the methods, taking the
   * currency, within its limits.
   */
  public static void availability(
      Driver d, Money amount, List<String> methods, boolean checkLimits) {
    DriverConfig config = d.config();
    String name = config.name();
    if (!config.isEnabled()) {
      throw EgypayException.unavailable(name, "disabled");
    }
    List<String> missing = d.gateway().configKeys().missing(config);
    if (!missing.isEmpty()) {
      throw EgypayException.notConfigured(name, String.join(", ", missing));
    }
    Capabilities caps = d.capabilities();
    List<String> allowed = config.methods() == null ? List.of() : config.methods();
    for (String method : methods) {
      if (method.equals("other")) {
        continue;
      }
      if (!caps.methods().isEmpty() && !caps.methods().contains(method)) {
        throw EgypayException.unavailable(name, "does not offer " + method);
      }
      if (!allowed.isEmpty() && !allowed.contains(method)) {
        throw EgypayException.unavailable(name, method + " is not enabled");
      }
    }
    String code = amount.currency();
    List<String> currencies = config.currencies() == null ? List.of() : config.currencies();
    if (!currencies.isEmpty() && !currencies.contains(code)) {
      throw EgypayException.unavailable(name, "does not take " + code);
    }
    if (caps.currencies().currencies() != null && !caps.currencies().currencies().contains(code)) {
      throw EgypayException.unavailable(name, "does not take " + code);
    }
    Long providerMin = caps.currencies().minimums().get(code);
    if (providerMin != null && amount.minor() < providerMin) {
      throw EgypayException.unavailable(
          name, "below the provider's minimum of " + new Money(providerMin, code).decimal());
    }
    if (!checkLimits) {
      return;
    }
    Long min = config.minMinor();
    if (min != null && amount.minor() < min) {
      throw EgypayException.unavailable(
          name, "below the minimum of " + new Money(min, code).decimal());
    }
    Long max = config.maxMinor();
    if (max != null && amount.minor() > max) {
      throw EgypayException.unavailable(
          name, "above the maximum of " + new Money(max, code).decimal());
    }
  }
}
