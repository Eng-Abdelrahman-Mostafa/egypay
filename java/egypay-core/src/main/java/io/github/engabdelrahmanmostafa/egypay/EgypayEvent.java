package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Dispute;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Source;

/** Every event egypay dispatches. {@link #name()} is the event's name in every implementation. */
public sealed interface EgypayEvent {
  /** The event's name (PaymentSucceeded, WebhookReceived, …). */
  String name();

  /** An event about a stored payment. */
  sealed interface PaymentEvent extends EgypayEvent {
    PaymentTransaction payment();
  }

  /** A payment became paid. */
  record PaymentSucceeded(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentSucceeded";
    }
  }

  /** A payment was authorized (to capture later). */
  record PaymentAuthorized(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentAuthorized";
    }
  }

  /** A payment failed. */
  record PaymentFailed(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentFailed";
    }
  }

  /** A payment expired unpaid. */
  record PaymentExpired(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentExpired";
    }
  }

  /** A payment was cancelled. */
  record PaymentCancelled(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentCancelled";
    }
  }

  /** A payment was voided. */
  record PaymentVoided(PaymentTransaction payment) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentVoided";
    }
  }

  /**
   * (Part of) a payment was refunded. amount is what this change refunded (null when unknown);
   * refund is egypay's refund row when the refund was made through egypay.
   */
  record PaymentRefunded(PaymentTransaction payment, Money amount, PaymentRefund refund)
      implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentRefunded";
    }
  }

  /** A payment moved from one status to another. */
  record PaymentStatusChanged(PaymentTransaction payment, Status from, Status to, Source source)
      implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentStatusChanged";
    }
  }

  /**
   * The provider reported a settlement whose amount or currency differs from the payment's (or no
   * amount); the payment was not settled.
   */
  record AmountMismatch(
      PaymentTransaction payment,
      Money expected,
      Money received,
      Status reportedStatus,
      Source source)
      implements PaymentEvent {
    @Override
    public String name() {
      return "AmountMismatch";
    }
  }

  /** A payment needs a person to look at it (paid twice, paid after failing…). */
  record PaymentNeedsReview(PaymentTransaction payment, String reason) implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentNeedsReview";
    }
  }

  /** The provider reported a dispute (chargeback) on a payment. */
  record PaymentDisputed(PaymentTransaction payment, Dispute dispute, Money amount)
      implements PaymentEvent {
    @Override
    public String name() {
      return "PaymentDisputed";
    }
  }

  /** A verified webhook was stored (duplicate when its event was received before). */
  record WebhookReceived(String provider, String tenantId, WebhookEvent event, boolean duplicate)
      implements EgypayEvent {
    @Override
    public String name() {
      return "WebhookReceived";
    }
  }

  /** A webhook was refused (bad or missing signature, stale, unknown driver…). */
  record WebhookRejected(String provider, String tenantId, String reason, int status)
      implements EgypayEvent {
    @Override
    public String name() {
      return "WebhookRejected";
    }
  }
}
