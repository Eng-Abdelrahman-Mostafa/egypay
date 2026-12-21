/** egypay's events and the dispatcher that receives them. */
import type { Ctx } from './gateway/ctx.js';
import { EgypayError, errFramework } from './gateway/errors.js';
import type { Dispute, WebhookEvent } from './gateway/gateway.js';
import type { Money } from './gateway/money.js';
import type { Status } from './gateway/status.js';
import type { PaymentRefund, PaymentTransaction, Source } from './store/store.js';

/**
 * Receives egypay's events. dispatch runs every listener for the event; a thrown error (or a
 * rejected promise) makes the outbox deliver the event again later.
 */
export interface EventDispatcher {
  dispatch(event: EgypayEvent, ctx: Ctx): void | Promise<void>;
}

/** A function as an EventDispatcher. */
export function dispatcherFunc(fn: (event: EgypayEvent, ctx: Ctx) => void | Promise<void>): EventDispatcher {
  return { dispatch: fn };
}

/** A payment became paid. */
export class PaymentSucceeded {
  readonly name = 'PaymentSucceeded';
  constructor(readonly payment: PaymentTransaction) {}
}

/** A payment was authorized (to capture later). */
export class PaymentAuthorized {
  readonly name = 'PaymentAuthorized';
  constructor(readonly payment: PaymentTransaction) {}
}

/** A payment failed. */
export class PaymentFailed {
  readonly name = 'PaymentFailed';
  constructor(readonly payment: PaymentTransaction) {}
}

/** A payment expired unpaid. */
export class PaymentExpired {
  readonly name = 'PaymentExpired';
  constructor(readonly payment: PaymentTransaction) {}
}

/** A payment was cancelled. */
export class PaymentCancelled {
  readonly name = 'PaymentCancelled';
  constructor(readonly payment: PaymentTransaction) {}
}

/** A payment was voided. */
export class PaymentVoided {
  readonly name = 'PaymentVoided';
  constructor(readonly payment: PaymentTransaction) {}
}

/**
 * (Part of) a payment was refunded. amount is what this change refunded (null when unknown);
 * refund is egypay's refund row when the refund was made through egypay.
 */
export class PaymentRefunded {
  readonly name = 'PaymentRefunded';
  constructor(
    readonly payment: PaymentTransaction,
    readonly amount: Money | null,
    readonly refund: PaymentRefund | null,
  ) {}
}

/** A payment moved from one status to another. */
export class PaymentStatusChanged {
  readonly name = 'PaymentStatusChanged';
  constructor(
    readonly payment: PaymentTransaction,
    readonly from: Status,
    readonly to: Status,
    readonly source: Source,
  ) {}
}

/**
 * The provider reported a settlement whose amount or currency differs from the payment's (or no
 * amount); the payment was not settled.
 */
export class AmountMismatch {
  readonly name = 'AmountMismatch';
  constructor(
    readonly payment: PaymentTransaction,
    readonly expected: Money,
    readonly received: Money | null,
    readonly reportedStatus: Status,
    readonly source: Source,
  ) {}
}

/** A payment needs a person to look at it (paid twice, paid after failing…). */
export class PaymentNeedsReview {
  readonly name = 'PaymentNeedsReview';
  constructor(
    readonly payment: PaymentTransaction,
    readonly reason: string,
  ) {}
}

/** The provider reported a dispute (chargeback) on a payment. */
export class PaymentDisputed {
  readonly name = 'PaymentDisputed';
  constructor(
    readonly payment: PaymentTransaction,
    readonly dispute: Dispute,
    readonly amount: Money | null,
  ) {}
}

/** A verified webhook was stored (duplicate when its event was received before). */
export class WebhookReceived {
  readonly name = 'WebhookReceived';
  constructor(
    readonly provider: string,
    readonly tenantId: string,
    readonly event: WebhookEvent,
    readonly duplicate: boolean,
  ) {}
}

/** A webhook was refused (bad or missing signature, stale, unknown driver…). */
export class WebhookRejected {
  readonly name = 'WebhookRejected';
  constructor(
    readonly provider: string,
    readonly tenantId: string,
    readonly reason: string,
    readonly status: number,
  ) {}
}

/** Every event egypay dispatches. */
export type EgypayEvent =
  | PaymentSucceeded
  | PaymentAuthorized
  | PaymentFailed
  | PaymentExpired
  | PaymentCancelled
  | PaymentVoided
  | PaymentRefunded
  | PaymentStatusChanged
  | AmountMismatch
  | PaymentNeedsReview
  | PaymentDisputed
  | WebhookReceived
  | WebhookRejected;

/** Events collected during a transaction, to dispatch after it committed. */
export class Pending {
  readonly events: EgypayEvent[] = [];

  push(event: EgypayEvent): void {
    this.events.push(event);
  }

  /** The events of a status change (and the change itself when the status moved). */
  statusChanged(payment: PaymentTransaction, from: Status, source: Source, refunded: Money | null, refund: PaymentRefund | null): void {
    switch (payment.status) {
      case 'paid':
        this.events.push(new PaymentSucceeded(payment));
        break;
      case 'authorized':
        this.events.push(new PaymentAuthorized(payment));
        break;
      case 'failed':
        this.events.push(new PaymentFailed(payment));
        break;
      case 'expired':
        this.events.push(new PaymentExpired(payment));
        break;
      case 'cancelled':
        this.events.push(new PaymentCancelled(payment));
        break;
      case 'voided':
        this.events.push(new PaymentVoided(payment));
        break;
      case 'refunded':
      case 'partially_refunded':
        this.events.push(new PaymentRefunded(payment, refunded, refund));
        break;
    }
    if (from === payment.status) return;
    this.events.push(new PaymentStatusChanged(payment, from, payment.status, source));
  }

  /** Send every event; the first listener error (every event is tried). */
  async dispatch(ctx: Ctx, dispatch: (ctx: Ctx, event: EgypayEvent) => Promise<unknown>, log: (error: unknown) => void): Promise<unknown> {
    let first: unknown = null;
    for (const event of this.events) {
      try {
        await dispatch(ctx, event);
      } catch (error) {
        log(error);
        if (first === null) first = error;
      }
    }
    return first;
  }
}

/** A listener's error as an egypay error (egypay errors pass through). */
export function listenerError(error: unknown): EgypayError | null {
  if (error === null || error === undefined) return null;
  if (error instanceof EgypayError) return error;
  return errFramework(`an event listener failed: ${error instanceof Error ? error.message : String(error)}`, error);
}
