package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.Locale;

/**
 * A payout provider. No Egyptian gateway publishes a payout API whose request and callback
 * signatures can be verified against official code, so egypay ships only {@link FakePayouts}:
 * implement this interface for your provider and register it with {@link Egypay#extendPayouts}.
 */
public interface PayoutGateway {
  /** The driver name. */
  String name();

  /**
   * Send money; reference is egypay's unique reference for this payout (send it as the provider's
   * merchant transfer id so a retry is recognised).
   */
  Result send(Ctx ctx, DriverConfig config, String reference, Request request);

  /** Ask the provider for a payout's state. */
  Result status(Ctx ctx, DriverConfig config, String reference, String providerReference);

  /** A payout's state at the provider. */
  enum Status {
    PENDING,
    SUCCEEDED,
    FAILED;

    /** The status's name (pending, succeeded, failed). */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** A stored status (anything unknown is pending). */
    public static Status parse(String value) {
      return switch (value == null ? "" : value) {
        case "succeeded" -> SUCCEEDED;
        case "failed" -> FAILED;
        default -> PENDING;
      };
    }
  }

  /** What a payout driver reports: the status, the provider's id and its (redacted) answer. */
  record Result(Status status, String providerReference, Json raw) {}

  /**
   * Where a payout goes: amount, method (wallet, bank, card, instapay…), the recipient's account
   * (stored encrypted), the idempotency key, the recipient's name and driver-specific options.
   */
  record Request(
      Money amount,
      String method,
      String destination,
      String idempotencyKey,
      String recipientName,
      Json.Obj options) {
    public Request(Money amount, String method, String destination, String idempotencyKey) {
      this(amount, method, destination, idempotencyKey, null, Json.obj());
    }

    /** The request with a recipient name. */
    public Request withRecipientName(String name) {
      return new Request(amount, method, destination, idempotencyKey, name, options);
    }

    /** The request with its destination masked. */
    @Override
    public String toString() {
      return "PayoutRequest{amount: "
          + amount
          + ", method: "
          + method
          + ", destination: "
          + Payouts.destinationHint(destination)
          + ", idempotency_key: "
          + idempotencyKey
          + "}";
    }
  }
}
