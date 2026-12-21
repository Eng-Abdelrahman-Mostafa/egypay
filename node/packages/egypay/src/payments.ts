/**
 * The payment service: checkouts, inquiries, refunds, voids, captures, cancellations, manual
 * marks and reconciliation, kept in step with the providers.
 */
import { createHash } from 'node:crypto';
import { type SavedCard, chargeSavedCard, deleteSavedCard, keepCard, savedCards, withProviderCustomer } from './cards.js';
import { Payouts } from './payouts.js';
import { type Checkout, type CheckoutRequest, type Action, checkoutFrontend, primaryMethod, randomToken, validateCheckoutRequest } from './gateway/checkout.js';
import type { AmountPolicy } from './gateway/config.js';
import { type Ctx, background } from './gateway/ctx.js';
import {
  EgypayError,
  errCircuitOpen,
  errFramework,
  errIdempotencyConflict,
  errInvalidRequest,
  errInvalidState,
  errNotFound,
  errProvider,
  errRefundExceedsPaid,
  errUnsupported,
} from './gateway/errors.js';
import {
  type CardToken,
  type IncomingRequest,
  type Inquiry,
  type OperationResult,
  type OperationStatus,
  type RefundRequest,
  type WebhookEvent,
  supports,
} from './gateway/gateway.js';
import { toValue } from './gateway/json.js';
import { type Method, methodJson } from './gateway/method.js';
import { type Money, moneyDecimal } from './gateway/money.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import { type Status, canTransition, isPaid } from './gateway/status.js';
import * as intents from './intents.js';
import { intentAllowsCompletion, intentReview } from './intents.js';
import { type Driver, type Egypay, availability } from './manager.js';
import { OutboxRows, deliver, deliverOutbox } from './outbox.js';
import * as admin from './routing-admin.js';
import type { RoutedColumns } from './routed.js';
import * as routed from './routed.js';
import { fillRouted } from './routed.js';
import type { Decision, MergedRules, Report, RoutingContext, RuleEntry, RuleSet } from './routing/index.js';
import type { Route } from './routing/routing.js';
import type { SkippedGateway } from './routing/routing.js';
import { type Scope, ScopeCurrent, ownerOf, withTenant } from './scope.js';
import type { PaymentIntent } from './store/intents.js';
import * as store from './store/store.js';
import type { OutboxEntry, PaymentRefund, PaymentTransaction, Source, TransactionEvent, Values } from './store/store.js';
import {
  type WebhookOutcome,
  type WebhookResponse,
  handleAnyWebhook,
  handleWebhook,
  processReceipt,
  retryWebhooks,
} from './webhook.js';

/** A checkout's outcome: the stored payment and what the frontend does next. */
export class StartedPayment {
  constructor(
    readonly payment: PaymentTransaction,
    readonly checkout: Checkout,
    /** True when an idempotency key returned an earlier checkout. */
    readonly replayed = false,
    /** The intent the payment is an attempt of (routed checkouts and the picker). */
    readonly intent: PaymentIntent | null = null,
    /** The gateways a routed checkout passed over before this one, in order. */
    readonly skipped: SkippedGateway[] = [],
  ) {}

  /** What a frontend needs to continue the checkout. */
  frontend(): Record<string, unknown> {
    return checkoutFrontend(this.checkout);
  }
}

/** A payment reconciliation could not inquire. */
export interface ReconcileFailure {
  reference: string;
  error: string;
}

/** What a reconciliation did. */
export interface ReconcileReport {
  checked: number;
  changed: number;
  failed: ReconcileFailure[];
}

/** A reported status change, from a webhook, an inquiry, an operation or a person. */
export interface Update {
  status: Status;
  rawStatus: string | null;
  amount: Money | null;
  refunded: Money | null;
  providerReference: string | null;
  transactionId: string | null;
  method: Method | null;
  payload: unknown;
  source: Source;
  note: string | null;
  policy: AmountPolicy;
  card: CardToken | null;
  payerCountry: string | null;
  settled: Money | null;
  customerPaid: Money | null;
}

/** @internal */
export function statusUpdate(status: Status, source: Source): Update {
  return {
    status,
    rawStatus: null,
    amount: null,
    refunded: null,
    providerReference: null,
    transactionId: null,
    method: null,
    payload: null,
    source,
    note: null,
    policy: 'exact',
    card: null,
    payerCountry: null,
    settled: null,
    customerPaid: null,
  };
}

/** @internal */
export function fromInquiry(inquiry: Inquiry): Update {
  return {
    ...statusUpdate(inquiry.status, 'inquiry'),
    rawStatus: inquiry.raw_status,
    amount: inquiry.amount,
    refunded: inquiry.refunded,
    providerReference: inquiry.provider_reference,
    transactionId: inquiry.transaction_id,
    method: inquiry.method,
    payload: inquiry.raw,
    card: inquiry.card,
    payerCountry: inquiry.payer_country,
    settled: inquiry.settled,
    customerPaid: inquiry.customer_paid,
  };
}

/**
 * @internal A refund or void event's amount is the refund's, not the payment's, so it is
 * checked only for payment events.
 */
export function fromWebhook(event: WebhookEvent): Update {
  const u: Update = {
    ...statusUpdate(event.status, 'webhook'),
    rawStatus: event.raw_status,
    providerReference: event.provider_reference,
    transactionId: event.transaction_id,
    method: event.method,
    payload: event.raw,
    payerCountry: event.payer_country,
  };
  if (event.kind === 'payment') {
    u.amount = event.amount;
    u.card = event.card;
  }
  return u;
}

/** @internal The outcome of applying an update. */
export interface Applied {
  payment: PaymentTransaction | null;
  changed: boolean;
  mismatch: boolean;
}

/**
 * What a checkout asked for, so an idempotency key reused for a different payment is refused:
 * sha256 of "provider|amount minor|currency|method kinds".
 */
export function fingerprint(provider: string, request: CheckoutRequest): string {
  const kinds = request.methods.map((m) => m.type);
  const text = `${provider}|${request.amount.minor}|${request.amount.currency}|${kinds.join(',')}`;
  return createHash('sha256').update(text).digest('hex');
}

function timestampColumn(status: Status): string {
  switch (status) {
    case 'authorized':
      return 'authorized_at';
    case 'paid':
      return 'paid_at';
    case 'failed':
      return 'failed_at';
    case 'refunded':
    case 'partially_refunded':
      return 'refunded_at';
    case 'voided':
      return 'voided_at';
    case 'expired':
      return 'expired_at';
    case 'cancelled':
      return 'cancelled_at';
  }
  return '';
}

function refundStatus(refunded: bigint, amount: bigint): Status {
  return refunded >= amount ? 'refunded' : 'partially_refunded';
}

const minBig = (a: bigint, b: bigint) => (a < b ? a : b);
const maxBig = (a: bigint, b: bigint) => (a > b ? a : b);

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));
const ambiguous = (error: unknown) => error instanceof EgypayError && error.isAmbiguous();

/**
 * Stores payments and keeps them in step with the providers. It works on one scope's records
 * (the current owner by default).
 */
export class Payments {
  constructor(
    readonly e: Egypay,
    readonly scopeValue: Scope = ScopeCurrent,
  ) {}

  /** The manager. */
  egypay(): Egypay {
    return this.e;
  }

  /** The service on another scope's records. */
  scope(scope: Scope): Payments {
    return new Payments(this.e, scope);
  }

  /** The service's scope. */
  currentScope(): Scope {
    return this.scopeValue;
  }

  /** The owner the service's scope stands for in ctx. */
  owner(ctx: Ctx = background): Owner {
    return ownerOf(ctx, this.scopeValue);
  }

  /** @internal ctx bound to the database owner's records live in, running as owner. */
  in(ctx: Ctx, owner: Owner): Ctx {
    return withTenant(this.e.storage(ctx, owner), owner);
  }

  #url(kind: string, provider: string, owner: Owner): string {
    const config = this.e.config();
    let url = config.appUrl.replace(/\/+$/, '') + '/' + config.prefix + '/' + kind + '/' + provider;
    if (owner !== CENTRAL_OWNER) url += '/' + owner;
    return url;
  }

  /** The webhook URL of a gateway for the service's owner. */
  webhookUrl(provider: string, ctx: Ctx = background): string {
    return this.#url('webhooks', provider, this.owner(ctx));
  }

  /** The return URL of a gateway for the service's owner. */
  returnUrl(provider: string, ctx: Ctx = background): string {
    return this.#url('return', provider, this.owner(ctx));
  }

  /** The payout service for this scope. */
  payouts(): Payouts {
    return new Payouts(this);
  }

  /** The active cards saved for customer in this scope, newest first. */
  savedCards(customer: string, ctx: Ctx = background): Promise<SavedCard[]> {
    return savedCards(this, customer, ctx);
  }

  /** Forget a saved card (the token is erased). */
  deleteSavedCard(id: bigint, ctx: Ctx = background): Promise<void> {
    return deleteSavedCard(this, id, ctx);
  }

  /**
   * Charge saved card cardId; the request's customer id must be the card's customer. It runs on
   * the gateway that saved the card and is stored like any checkout.
   */
  chargeSavedCard(cardId: bigint, request: CheckoutRequest, ctx: Ctx = background): Promise<StartedPayment> {
    return chargeSavedCard(this, cardId, request, ctx);
  }

  /** A gateway with owner's credentials (and owner's egypay settings). */
  async driverFor(owner: Owner, name: string, ctx: Ctx = background): Promise<Driver> {
    const driver = await this.e.driverFor(owner, name, ctx);
    return this.e.withOwnerSettings(ctx, owner, driver);
  }

  /**
   * Start a payment on provider ('' for the default gateway): reserve the row, call the provider
   * outside any transaction and store the outcome.
   */
  async checkout(provider: string, request: CheckoutRequest, ctx: Ctx = background): Promise<StartedPayment> {
    const owner = this.owner(ctx);
    if (provider === '') provider = await this.e.defaultDriverName(withTenant(ctx, owner));
    return this.start(ctx, owner, provider, request, null);
  }

  /** @internal */
  start(ctx: Ctx, owner: Owner, provider: string, request: CheckoutRequest, savedCard: CardToken | null): Promise<StartedPayment> {
    return this.startAttempt(ctx, owner, provider, request, null, savedCard, null);
  }

  /** @internal start for an attempt of intent (null: a plain checkout); routed carries what a rules-routed attempt records. */
  async startAttempt(
    ctx: Ctx,
    owner: Owner,
    provider: string,
    request: CheckoutRequest,
    intent: PaymentIntent | null,
    savedCard: CardToken | null,
    routed: RoutedColumns | null,
  ): Promise<StartedPayment> {
    validateCheckoutRequest(request);
    let beneficiary = '';
    if (request.on_behalf_of !== null && request.on_behalf_of !== undefined) {
      if (owner !== CENTRAL_OWNER || request.on_behalf_of === '') {
        throw errInvalidRequest('only the central application collects on behalf of a tenant');
      }
      const tenants = this.e.tenancy();
      if (tenants !== null) {
        let found;
        try {
          found = await tenants.tenant(ctx, request.on_behalf_of);
        } catch (error) {
          throw errFramework(messageOf(error), error);
        }
        if (found === undefined) throw errNotFound(`tenant \`${request.on_behalf_of}\``);
      }
      beneficiary = request.on_behalf_of;
    }
    const driver = await this.driverFor(owner, provider, ctx);
    const kinds = request.methods.map((m) => m.type);
    // A rules-routed attempt was checked against per-currency limits by the decision.
    availability(driver, request.amount, kinds, routed === null);
    if (!(await driver.circuitClosed(ctx))) throw errCircuitOpen(provider);
    const tenant = owner;
    const print = fingerprint(provider, request);
    const sctx = this.in(ctx, owner);

    if (intent === null && request.idempotency_key !== null && request.idempotency_key !== undefined) {
      const key = request.idempotency_key;
      const existing = await store.findByIdempotencyKey(sctx, tenant, key);
      if (existing !== null) {
        const started = replay(existing, print, key);
        if (started !== null) return started;
        await store.removeByIdempotencyKey(sctx, tenant, key);
      }
    }

    if (request.webhook_url === null || request.webhook_url === undefined) request.webhook_url = this.#url('webhooks', provider, owner);
    if (request.return_url === null || request.return_url === undefined) request.return_url = this.#url('return', provider, owner);
    // A provider that keeps customers (Stripe) reuses the one it made for this customer.
    await withProviderCustomer(sctx, tenant, provider, request);
    const metadata: Record<string, unknown> = { ...request.metadata };
    const save = request.options?.save_card;
    if (save === true || save === 'true') metadata.egypay_save_card = true;
    const newTransaction: store.NewTransaction = {
      tenantId: tenant,
      provider,
      driver: driver.config().driver,
      reference: request.reference,
      idempotencyKey: request.idempotency_key,
      fingerprint: print,
      amount: request.amount,
      method: primaryMethod(request) ?? null,
      description: request.description,
      customer: toValue(request.customer),
      metadata,
      beneficiaryId: beneficiary,
    };
    fillRouted(routed, newTransaction, intent);
    const id = await store.insertTransaction(sctx, newTransaction);
    if (id === null) {
      // Lost a race on the idempotency key, or the reference is taken.
      if (request.idempotency_key !== null && request.idempotency_key !== undefined) {
        const existing = await store.findByIdempotencyKey(sctx, tenant, request.idempotency_key);
        if (existing !== null) {
          const started = replay(existing, print, request.idempotency_key);
          if (started !== null) return started;
        }
      }
      throw errInvalidRequest(`payment reference \`${request.reference}\` is already used`);
    }

    let checkout: Checkout;
    try {
      checkout = savedCard !== null ? await driver.chargeSaved(request, savedCard, ctx) : await driver.checkout(request, ctx);
    } catch (error) {
      try {
        await this.recordFailedStart(sctx, id, error);
      } catch (recordError) {
        this.e.log().error('egypay could not record a failed checkout', { reference: request.reference, error: messageOf(recordError) });
      }
      throw error;
    }

    const settled = checkout.status === 'paid' || checkout.status === 'authorized';
    const created = checkout.status;
    let out = new OutboxRows();
    await store.transaction(sctx, async () => {
      out = new OutboxRows();
      await store.update(sctx, id, {
        provider_reference: checkout.provider_reference,
        action: store.jsonText(checkout.action),
        raw_request: store.jsonText(checkout.raw_request),
        raw_response: store.jsonText(checkout.raw_response),
      });
      // A webhook may already have moved the payment on: only a payment still pending takes the
      // creation status.
      if (created === 'requires_action') await store.updateIfStatus(sctx, id, 'pending', { status: created });
      const to: Status = settled ? 'pending' : created;
      const history = await store.recordEvent(sctx, id, null, to, 'checkout', null, null, null);
      const payment = await store.findId(sctx, id);
      if (payment !== null) await out.mirror(sctx, payment, history);
    });
    await deliver(this, ctx, owner, out);
    let payment: PaymentTransaction | null;
    if (settled) {
      // A charge that settled on creation (a saved card): the same checks and events as a webhook.
      const u = statusUpdate(created, 'checkout');
      u.policy = driver.config().amountPolicy();
      u.amount = checkout.amount;
      u.providerReference = checkout.provider_reference;
      payment = (await this.apply(ctx, owner, id, u)).payment;
    } else {
      payment = await store.findId(sctx, id);
    }
    if (payment === null) throw errNotFound(`payment \`${request.reference}\``);
    this.e.log().info('egypay checkout stored', { provider, reference: payment.reference, status: payment.status });
    return new StartedPayment(payment, checkout);
  }

  /** @internal */
  async recordFailedStart(sctx: Ctx, id: bigint, cause: unknown): Promise<void> {
    const message = messageOf(cause);
    const unknown = ambiguous(cause);
    await store.transaction(sctx, async () => {
      if (unknown) {
        await store.update(sctx, id, { last_error: message });
        await store.recordEvent(sctx, id, 'pending', 'pending', 'checkout', null, 'outcome unknown, left for reconciliation: ' + message, null);
        return;
      }
      await store.update(sctx, id, { status: 'failed', failed_at: store.now(sctx), last_error: message });
      await store.recordEvent(sctx, id, 'pending', 'failed', 'checkout', null, message, null);
    });
  }

  /** The payment with reference (null when there is none). */
  find(reference: string, ctx: Ctx = background): Promise<PaymentTransaction | null> {
    const owner = this.owner(ctx);
    return store.find(this.in(ctx, owner), owner, reference);
  }

  /** The payment with reference (`not_found` when there is none). */
  async findOrFail(reference: string, ctx: Ctx = background): Promise<PaymentTransaction> {
    const payment = await this.find(reference, ctx);
    if (payment === null) throw errNotFound(`payment \`${reference}\``);
    return payment;
  }

  /** A payment's status history, oldest first. */
  async history(reference: string, ctx: Ctx = background): Promise<TransactionEvent[]> {
    const payment = await this.findOrFail(reference, ctx);
    return store.history(this.in(ctx, payment.tenantId), payment.id);
  }

  /** A payment's refunds, oldest first. */
  async refunds(reference: string, ctx: Ctx = background): Promise<PaymentRefund[]> {
    const payment = await this.findOrFail(reference, ctx);
    return store.refundsOf(this.in(ctx, payment.tenantId), payment.id);
  }

  /** A payment's outbox entries, oldest first. */
  async outbox(reference: string, ctx: Ctx = background): Promise<OutboxEntry[]> {
    const payment = await this.findOrFail(reference, ctx);
    return store.outboxFor(this.in(ctx, payment.tenantId), payment.id);
  }

  /** Inquire the provider and apply what it reports. */
  async sync(reference: string, ctx: Ctx = background): Promise<PaymentTransaction | null> {
    const payment = await this.findOrFail(reference, ctx);
    return (await this.syncPayment(ctx, payment)).payment;
  }

  /** @internal Store the provider's ids a verified webhook named, when the payment lacks them. */
  async rememberIds(ctx: Ctx, payment: PaymentTransaction, providerReference: string | null, transactionId: string | null): Promise<PaymentTransaction> {
    const values: Values = {};
    if (payment.providerReference === null && providerReference !== null && providerReference !== '') values.provider_reference = providerReference;
    if (payment.transactionId === null && transactionId !== null && transactionId !== '') values.transaction_id = transactionId;
    if (Object.keys(values).length === 0) return payment;
    const sctx = this.in(ctx, payment.tenantId);
    await store.update(sctx, payment.id, values);
    const found = await store.findId(sctx, payment.id);
    if (found === null) throw errNotFound(`payment #${payment.id}`);
    return found;
  }

  /** @internal */
  async syncPayment(ctx: Ctx, payment: PaymentTransaction): Promise<Applied> {
    if (store.isMirror(payment)) {
      throw errInvalidState(payment.reference, 'a mirror', 'inquired (it follows the collecting payment)');
    }
    const owner = payment.tenantId;
    const driver = await this.driverFor(owner, payment.provider, ctx);
    let inquiry = await driver.inquire(store.paymentRef(payment), ctx);
    if (inquiry.completion !== null && (inquiry.status === 'pending' || inquiry.status === 'requires_action')) {
      const completed = await this.completeOnce(ctx, owner, payment, driver);
      if (completed !== null) inquiry = completed;
    }
    const u = fromInquiry(inquiry);
    u.policy = driver.config().amountPolicy();
    return this.apply(ctx, owner, payment.id, u);
  }

  /**
   * Ask the provider to complete a payment that needs it, once (claimed under the row, so
   * parallel inquiries don't complete twice).
   */
  async completeOnce(ctx: Ctx, owner: Owner, payment: PaymentTransaction, driver: Driver): Promise<Inquiry | null> {
    const staleSeconds = 120;
    const sctx = this.in(ctx, owner);
    let claimed = false;
    await store.transaction(sctx, async () => {
      claimed = false;
      if (!(await intentAllowsCompletion(sctx, payment))) return;
      claimed = await store.claimCompletion(sctx, payment.id, staleSeconds);
    });
    if (!claimed) return null;
    try {
      return await driver.complete(store.paymentRef(payment), ctx);
    } catch (error) {
      if (!ambiguous(error)) {
        // The provider certainly did nothing: the next sync may try again.
        await store.update(sctx, payment.id, { completion_requested_at: null });
      }
      throw error;
    }
  }

  /** @internal Apply an update under the payment's row lock and deliver the events it produced. */
  async apply(ctx: Ctx, owner: Owner, id: bigint, u: Update): Promise<Applied> {
    const sctx = this.in(ctx, owner);
    let result: Applied = { payment: null, changed: false, mismatch: false };
    let out = new OutboxRows();
    await store.transaction(sctx, async () => {
      [result, out] = await applyLocked(sctx, id, u);
      await keepCard(this, sctx, u, result);
    });
    await deliver(this, ctx, owner, out);
    return result;
  }

  /**
   * Refund (part of) a payment. The amount is reserved under the payment's row before the
   * provider is called, so parallel refunds never exceed it; a refund reference already used
   * returns that refund.
   */
  async refund(reference: string, request: RefundRequest, ctx: Ctx = background): Promise<PaymentRefund> {
    const payment = await this.findOrFail(reference, ctx);
    const owner = payment.tenantId;
    if (store.isMirror(payment)) throw errInvalidState(payment.reference, 'a mirror', 'refunded here (refund the collecting payment)');
    if (request.amount.minor <= 0n) throw errInvalidRequest('a refund amount must be positive');
    if (request.amount.currency !== payment.amount.currency) {
      throw errInvalidRequest(`a ${payment.amount.currency} payment cannot be refunded in ${request.amount.currency}`);
    }
    if (request.refund_reference === '') request.refund_reference = 'ref_' + randomToken(24);
    const sctx = this.in(ctx, owner);
    const existing = await store.findRefund(sctx, payment.tenantId, request.refund_reference);
    if (existing !== null) {
      if (existing.paymentTransactionId !== payment.id || existing.amountMinor !== request.amount.minor) {
        throw errIdempotencyConflict(request.refund_reference);
      }
      return existing;
    }
    const driver = await this.driverFor(owner, payment.provider, ctx);
    const caps = driver.capabilities();
    if (!supports(caps, 'refund')) throw errUnsupported(driver.config().driver, 'refund');
    const refundReference = request.refund_reference;
    let reserved: PaymentRefund | null = null;
    await store.transaction(sctx, async () => {
      const current = await store.lock(sctx, payment.id);
      if (current.status !== 'paid' && current.status !== 'partially_refunded') {
        throw errInvalidState(current.reference, current.status, 'refunded');
      }
      const refunds = await store.refundsOf(sctx, current.id);
      let inFlight = 0n;
      for (const r of refunds) if (r.status === 'pending') inFlight += r.amountMinor;
      const refundable = current.amount.minor - current.refunded.minor - inFlight;
      if (request.amount.minor > refundable) {
        throw errRefundExceedsPaid(
          moneyDecimal(request.amount),
          moneyDecimal({ minor: maxBig(refundable, 0n), currency: current.amount.currency }),
        );
      }
      if (!caps.partial_refunds && request.amount.minor !== refundable) {
        throw errInvalidRequest(`\`${current.provider}\` only refunds the full remaining amount`);
      }
      reserved = await store.insertRefund(sctx, current, refundReference, refundReference, request.amount, request.reason);
      if (reserved === null) throw errIdempotencyConflict(refundReference);
    });
    const held = reserved as PaymentRefund | null;
    if (held === null) throw errIdempotencyConflict(refundReference);
    let result: OperationResult;
    try {
      result = await driver.refund(store.paymentRef(payment), request, ctx);
    } catch (error) {
      // A timeout or an unreadable answer may hide a refund the provider made: the reservation
      // stays pending until completeRefund settles it, so a retry can't refund twice. A clear
      // refusal releases it.
      await store.updateRefund(sctx, held.id, { status: ambiguous(error) ? 'pending' : 'failed', last_error: messageOf(error) });
      throw error;
    }
    return this.finishRefund(ctx, owner, held, result.status, result.provider_id, result.raw);
  }

  /** Settle a refund whose outcome was unknown (the provider confirmed it later). */
  async completeRefund(refundReference: string, status: OperationStatus, providerId: string | null = null, ctx: Ctx = background): Promise<PaymentRefund> {
    const owner = this.owner(ctx);
    const refund = await store.findRefund(this.in(ctx, owner), owner, refundReference);
    if (refund === null) throw errNotFound(`refund \`${refundReference}\``);
    return this.finishRefund(ctx, owner, refund, status, providerId, null);
  }

  /** @internal */
  async finishRefund(ctx: Ctx, owner: Owner, refund: PaymentRefund, status: OperationStatus, providerId: string | null, raw: unknown): Promise<PaymentRefund> {
    const sctx = this.in(ctx, owner);
    let stored: PaymentRefund | null = null;
    let out = new OutboxRows();
    await store.transaction(sctx, async () => {
      out = new OutboxRows();
      const current = await store.lock(sctx, refund.paymentTransactionId);
      stored = await store.findRefund(sctx, refund.tenantId, refund.refundReference);
      if (stored === null) throw errNotFound(`refund \`${refund.refundReference}\``);
      if (stored.status !== 'pending') return;
      const values: Values = {};
      if (providerId !== null) values.provider_id = providerId;
      if (raw !== null && raw !== undefined) values.raw = store.jsonText(raw);
      switch (status) {
        case 'pending':
          await store.updateRefund(sctx, stored.id, values);
          break;
        case 'failed':
          await store.updateRefund(sctx, stored.id, { ...values, status: 'failed' });
          break;
        case 'succeeded': {
          await store.updateRefund(sctx, stored.id, { ...values, status: 'succeeded' });
          // The refunded total is the larger of what the provider last reported and the refunds
          // egypay recorded as succeeded; never their sum.
          const refunds = await store.refundsOf(sctx, current.id);
          let recorded = 0n;
          for (const r of refunds) if (r.status === 'succeeded') recorded += r.amountMinor;
          const refunded = minBig(maxBig(current.refunded.minor, recorded), current.amount.minor);
          const next = refundStatus(refunded, current.amount.minor);
          const moves = canTransition(current.status, next);
          const change: Values = { refunded_minor: refunded, refunded_at: store.now(sctx) };
          if (moves) change.status = next;
          await store.update(sctx, current.id, change);
          const to = moves ? next : current.status;
          const amount = store.refundAmount(stored);
          const note = `refund ${stored.refundReference} of ${moneyDecimal(amount)}`;
          const history = await store.recordEvent(sctx, current.id, current.status, to, 'refund', null, note, raw ?? null);
          const payment = await store.findId(sctx, current.id);
          if (payment === null) throw errNotFound(`payment #${current.id}`);
          await out.statusChanged(sctx, payment, current.status, 'refund', amount, stored.refundReference, history);
          break;
        }
      }
      stored = await store.findRefund(sctx, refund.tenantId, refund.refundReference);
      if (stored === null) throw errNotFound(`refund \`${refund.refundReference}\``);
    });
    await deliver(this, ctx, owner, out);
    const done = stored as PaymentRefund | null;
    if (done === null) throw errNotFound(`refund \`${refund.refundReference}\``);
    if (done.status === 'failed') {
      let provider = '';
      try {
        provider = (await store.findId(sctx, done.paymentTransactionId))?.provider ?? '';
      } catch {
        // the error names no provider
      }
      throw errProvider(provider, 0, '', `refund \`${done.refundReference}\` failed`);
    }
    return done;
  }

  async #operate(
    ctx: Ctx,
    reference: string,
    operation: 'void' | 'capture' | 'cancel',
    allowed: Status[],
    target: Status,
    source: Source,
    call: (driver: Driver, payment: PaymentTransaction) => Promise<OperationResult>,
  ): Promise<PaymentTransaction> {
    const payment = await this.findOrFail(reference, ctx);
    const verb = operation === 'void' ? 'voided' : operation === 'capture' ? 'captured' : 'cancelled';
    if (!allowed.includes(payment.status) || store.isMirror(payment)) {
      throw errInvalidState(payment.reference, store.isMirror(payment) ? 'a mirror' : payment.status, verb);
    }
    const owner = payment.tenantId;
    const driver = await this.driverFor(owner, payment.provider, ctx);
    const result = await call(driver, payment);
    switch (result.status) {
      case 'succeeded': {
        const u = statusUpdate(target, source);
        u.payload = result.raw;
        const applied = await this.apply(ctx, owner, payment.id, u);
        if (applied.payment === null) throw errNotFound(`payment \`${reference}\``);
        return applied.payment;
      }
      case 'pending':
        return payment;
    }
    throw errProvider(driver.config().driver, 0, '', `the provider did not accept the ${operation} request`);
  }

  /** Void an authorized or paid payment. */
  void(reference: string, ctx: Ctx = background): Promise<PaymentTransaction> {
    return this.#operate(ctx, reference, 'void', ['authorized', 'paid'], 'voided', 'void', (d, payment) => d.void(store.paymentRef(payment), ctx));
  }

  /** Capture an authorized payment (amount null: all of it). */
  capture(reference: string, amount: Money | null = null, ctx: Ctx = background): Promise<PaymentTransaction> {
    return this.#operate(ctx, reference, 'capture', ['authorized'], 'paid', 'capture', (d, payment) =>
      d.capture(store.paymentRef(payment), amount ?? payment.amount, ctx),
    );
  }

  /** Cancel an open payment. */
  cancel(reference: string, ctx: Ctx = background): Promise<PaymentTransaction> {
    return this.#operate(ctx, reference, 'cancel', ['pending', 'requires_action'], 'cancelled', 'cancel', (d, payment) =>
      d.cancel(store.paymentRef(payment), ctx),
    );
  }

  /**
   * Move a payment to status by hand (a payment taken at a branch…), with a note in its history.
   * Only forward moves are allowed.
   */
  async mark(reference: string, status: Status, note: string, ctx: Ctx = background): Promise<PaymentTransaction> {
    const payment = await this.findOrFail(reference, ctx);
    if (store.isMirror(payment)) throw errInvalidState(payment.reference, 'a mirror', 'marked here (mark the collecting payment)');
    if (!canTransition(payment.status, status)) throw errInvalidState(payment.reference, payment.status, 'marked ' + status);
    const u = statusUpdate(status, 'manual');
    u.note = note;
    const result = await this.apply(ctx, payment.tenantId, payment.id, u);
    if (result.payment === null) throw errNotFound(`payment \`${reference}\``);
    return result.payment;
  }

  /**
   * Inquire open payments untouched for olderThanMs (at most limit, oldest first, no older than
   * the configured maximum age), then deliver events whose delivery failed earlier.
   */
  async reconcile(olderThanMs: number, limit: number, ctx: Ctx = background): Promise<ReconcileReport> {
    const owner = this.owner(ctx);
    const sctx = this.in(ctx, owner);
    const at = store.now(sctx);
    const before = new Date(at.getTime() - olderThanMs);
    const maxAge = Math.min(this.e.config().reconcileMaxAgeDays, 36_500);
    const notBefore = new Date(at.getTime() - maxAge * 24 * 3600 * 1000);
    const open = await store.staleOpen(sctx, before, notBefore, limit, owner);
    const report: ReconcileReport = { checked: 0, changed: 0, failed: [] };
    for (const payment of open) {
      report.checked++;
      let result: Applied;
      try {
        result = await this.syncPayment(ctx, payment);
      } catch (error) {
        await store.touch(sctx, payment.id);
        report.failed.push({ reference: payment.reference, error: messageOf(error) });
        continue;
      }
      if (result.changed) report.changed++;
      else await store.touch(sctx, payment.id);
    }
    // Events whose delivery failed earlier.
    await this.deliverOutbox(60_000, limit, ctx);
    return report;
  }

  // Webhooks (webhook.ts).

  /**
   * Verify a webhook for provider, store it once and apply it. The signature is checked before
   * anything is looked up or stored.
   */
  handleWebhook(provider: string, request: IncomingRequest, ctx: Ctx = background): Promise<WebhookResponse> {
    return handleWebhook(this, ctx, provider, request);
  }

  /**
   * Accept a webhook on the shared callback URL: the one gateway whose signature verifies it
   * (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
   */
  handleAnyWebhook(request: IncomingRequest, ctx: Ctx = background): Promise<WebhookResponse> {
    return handleAnyWebhook(this, ctx, request);
  }

  /** Process a stored webhook receipt (the queued job's work). */
  processReceipt(id: bigint, ctx: Ctx = background): Promise<WebhookOutcome> {
    return processReceipt(this, ctx, id);
  }

  /**
   * Process again the owner's receipts whose processing failed (last tried more than olderThanMs
   * ago, at most limit, fewer than maxAttempts tries).
   */
  retryWebhooks(olderThanMs: number, limit: number, maxAttempts: number, ctx: Ctx = background): Promise<{ tried: number; succeeded: number }> {
    return retryWebhooks(this, ctx, olderThanMs, limit, maxAttempts);
  }

  // Outbox (outbox.ts).

  /**
   * Deliver the service owner's events whose delivery failed (rows last touched more than
   * olderThanMs ago, at most limit).
   */
  deliverOutbox(olderThanMs: number, limit: number, ctx: Ctx = background): Promise<{ tried: number; delivered: number }> {
    return deliverOutbox(this, ctx, olderThanMs, limit);
  }

  // Intents (intents.ts) and the rules-routed checkout (routed.ts).

  /** Create an intent for request (an idempotency key returns the same intent). */
  createIntent(request: CheckoutRequest, ctx: Ctx = background): Promise<PaymentIntent> {
    return intents.createIntent(this, request, ctx);
  }

  /** An intent of this scope by reference (null when there is none). */
  intent(reference: string, ctx: Ctx = background): Promise<PaymentIntent | null> {
    return intents.findScopeIntent(this, reference, ctx);
  }

  /** The attempts of an intent, oldest first. */
  attempts(intentReference: string, ctx: Ctx = background): Promise<PaymentTransaction[]> {
    return intents.attempts(this, intentReference, ctx);
  }

  /** Cancel an open intent. */
  cancelIntent(intentReference: string, ctx: Ctx = background): Promise<PaymentIntent> {
    return intents.cancelIntent(this, intentReference, ctx);
  }

  /** Collect request through route's gateways (null: the configured route, or the routing rules). */
  checkoutRouted(request: CheckoutRequest, route: Route | null = null, ctx: Ctx = background): Promise<StartedPayment> {
    return intents.checkoutRouted(this, request, route, ctx);
  }

  /** Collect request with the routing rules and an explicit routing context. */
  checkoutRoutedWith(request: CheckoutRequest, context: RoutingContext | null, ctx: Ctx = background): Promise<StartedPayment> {
    return intents.checkoutRoutedWith(this, request, context, ctx);
  }

  /** Every gateway × method that could take an intent now, for a picker. */
  options(intentReference: string, ctx: Ctx = background): Promise<intents.GatewayOption[]> {
    return intents.options(this, intentReference, ctx);
  }

  /** Run the customer's choice for an intent. */
  execute(intentReference: string, selection: intents.Selection, ctx: Ctx = background): Promise<StartedPayment> {
    return intents.execute(this, intentReference, selection, ctx);
  }

  /** Refund an amount in the intent's (base) currency. */
  refundInBase(reference: string, baseAmount: Money, request: RefundRequest, ctx: Ctx = background): Promise<PaymentRefund> {
    return intents.refundInBase(this, reference, baseAmount, request, ctx);
  }

  /** The merged routing rules of this scope. */
  routingRules(ctx: Ctx = background): Promise<MergedRules> {
    return routed.routingRules(this, ctx);
  }

  /** The routing decision of an intent with today's facts (null when the scope has no rules). */
  decision(intentReference: string, ctx: Ctx = background): Promise<Decision | null> {
    return routed.decision(this, intentReference, ctx);
  }

  /** Take an intent's routing decision again with the current rules. */
  refreshDecision(intentReference: string, context: RoutingContext | null = null, ctx: Ctx = background): Promise<Decision | null> {
    return routed.refreshDecision(this, intentReference, context, ctx);
  }

  /** Evaluate the scope's rules for a routing context without storing anything. */
  simulate(context: RoutingContext, ctx: Ctx = background): Promise<Decision> {
    return routed.simulate(this, context, ctx);
  }

  /**
   * Validate the scope's merged routing rules against its live gateways; what merging the layers
   * ignored (a tenant rule naming a locked central rule) is added to the warnings.
   */
  validateRoutingRules(ctx: Ctx = background): Promise<Report> {
    return admin.validateRoutingRules(this, ctx);
  }

  /** Validate a rule set document against the scope's live gateways. */
  validateRuleSet(document: unknown, ctx: Ctx = background): Promise<Report> {
    return admin.validateRuleSet(this, document, ctx);
  }

  /**
   * Validate a rule and, when it has no errors, store it in the payment_routing_rules table for
   * this scope (at position, null: its place or last), recording who changed it. The report is
   * returned either way.
   */
  putRoutingRule(entry: RuleEntry, position: bigint | null = null, updatedBy: string | null = null, ctx: Ctx = background): Promise<Report> {
    return admin.putRoutingRule(this, entry, position, updatedBy, ctx);
  }

  /** Remove a stored rule of this scope; false when there was none. */
  deleteRoutingRule(id: string, ctx: Ctx = background): Promise<boolean> {
    return admin.deleteRoutingRule(this, id, ctx);
  }

  /** The rule set that routes exactly as the current (0.2) route does. */
  exportRoutingRules(ctx: Ctx = background): Promise<RuleSet> {
    return admin.exportRoutingRules(this, ctx);
  }
}

/**
 * Answer a checkout whose idempotency key was used before: the earlier checkout (same request),
 * null to start again (the earlier one failed before reaching the provider), or an error.
 */
function replay(existing: PaymentTransaction, print: string, key: string): StartedPayment | null {
  if (existing.fingerprint === null || existing.fingerprint !== print) throw errIdempotencyConflict(key);
  if (existing.action === null) {
    if (existing.status === 'failed') return null;
    const status = existing.lastError !== null ? "awaiting the provider's confirmation" : 'being created';
    throw errInvalidState(existing.reference, status, 'checked out again');
  }
  return startedFrom(existing, existing.action, true);
}

/** @internal */
export function startedFrom(payment: PaymentTransaction, action: Action, replayed: boolean): StartedPayment {
  return new StartedPayment(
    payment,
    {
      provider: payment.provider,
      reference: payment.reference,
      provider_reference: payment.providerReference,
      status: payment.status,
      action,
      amount: payment.amount,
      raw_request: payment.rawRequest,
      raw_response: payment.rawResponse,
    },
    replayed,
  );
}

function amountProblem(current: PaymentTransaction, u: Update, settles: boolean): string {
  if (!settles) return '';
  const checked = u.source === 'webhook' || u.source === 'inquiry' || u.source === 'checkout';
  if (u.amount === null) {
    return checked ? `amount missing: the provider reported ${u.status} without an amount` : '';
  }
  let ok = u.amount.currency === current.amount.currency;
  if (ok) ok = u.policy === 'at_least' ? u.amount.minor >= current.amount.minor : u.amount.minor === current.amount.minor;
  if (ok) return '';
  const atLeast = u.policy === 'at_least' ? 'at least ' : '';
  return (
    `amount mismatch: expected ${atLeast}${moneyDecimal(current.amount)} ${current.amount.currency}, ` +
    `provider reported ${moneyDecimal(u.amount)} ${u.amount.currency} as ${u.status}`
  );
}

/**
 * @internal Apply an update to the payment under its row lock: the forward-only status machine,
 * the amount check, refund totals, timestamps, history and outbox rows.
 */
export async function applyLocked(ctx: Ctx, id: bigint, u: Update): Promise<[Applied, OutboxRows]> {
  const out = new OutboxRows();
  const current = await store.lock(ctx, id);
  const reload = async () => {
    const payment = await store.findId(ctx, id);
    if (payment === null) throw errNotFound(`payment #${id}`);
    return payment;
  };
  const from = current.status;

  // Settling needs the provider's amount and currency to match the stored ones.
  const settles = (u.status === 'paid' || u.status === 'authorized') && canTransition(current.status, u.status);
  const problem = amountProblem(current, u, settles);
  if (problem !== '') {
    await store.update(ctx, id, { last_error: problem });
    const history = await store.recordEvent(ctx, id, from, current.status, u.source, u.rawStatus, problem, u.payload ?? null);
    const payment = await reload();
    await out.mismatch(ctx, payment, u, history);
    return [{ payment, changed: false, mismatch: true }, out];
  }

  const values: Values = {};
  let touched = false;
  if (current.providerReference === null && u.providerReference !== null && u.providerReference !== '') {
    values.provider_reference = u.providerReference;
    touched = true;
  }
  if (
    u.transactionId !== null &&
    u.transactionId !== '' &&
    current.transactionId !== u.transactionId &&
    (current.transactionId === null || ((u.status === 'paid' || u.status === 'authorized') && !isPaid(current.status)))
  ) {
    values.transaction_id = u.transactionId;
    touched = true;
  }

  // Refund totals reported by the provider (refunds made outside egypay, or inquiries).
  let target = u.status;
  let refunded = current.refunded.minor;
  if (u.refunded !== null && u.refunded.currency === current.amount.currency && u.refunded.minor > current.refunded.minor) {
    refunded = minBig(u.refunded.minor, current.amount.minor);
  } else if (u.status === 'refunded') {
    if (current.refunded.minor === 0n) {
      // Refunded outside egypay with no total reported: the provider says all of it.
      refunded = current.amount.minor;
    } else {
      // Some providers flag any refund as "refunded": the stored total stands.
      target = refundStatus(current.refunded.minor, current.amount.minor);
    }
  }
  const refundDelta = refunded - current.refunded.minor;
  const refundProgress = refundDelta > 0n && (isPaid(current.status) || isPaid(u.status));
  if (refundProgress) {
    target = refundStatus(refunded, current.amount.minor);
    values.refunded_minor = refunded;
    values.refunded_at = store.now(ctx);
    touched = true;
  }

  const transition = canTransition(current.status, target);
  let review = '';
  if (transition) {
    values.status = target;
    const column = timestampColumn(target);
    if (column !== '' && column !== 'refunded_at') values[column] = store.now(ctx);
    if (u.method !== null) values.method = store.jsonText(methodJson(u.method));
    if (settles && u.amount !== null) values.paid_minor = u.amount.minor;
    if (target === 'paid' && (current.status === 'failed' || current.status === 'expired' || current.status === 'cancelled')) {
      review = `paid after it was ${current.status}: the customer may have paid twice`;
    }
    touched = true;
  }
  if ((transition || touched) && u.rawStatus !== null) values.raw_status = u.rawStatus;
  if (touched) {
    const ok = await store.updateIfStatus(ctx, id, current.status, values);
    if (!ok) {
      // Another writer changed the status between the read and this write: its change stands.
      return [{ payment: await reload(), changed: false, mismatch: false }, out];
    }
  }

  // What the provider reports about the payer and the settlement, kept once.
  const extra: Values = {};
  if (current.payerCountry === null && u.payerCountry !== null) {
    const country = normalizeCountry(u.payerCountry);
    if (country !== '') extra.payer_country = country;
  }
  if (current.settled === null && u.settled !== null) {
    extra.settled_minor = u.settled.minor;
    extra.settled_currency = u.settled.currency;
  }
  if (current.customerPaid === null && u.customerPaid !== null) {
    extra.customer_paid_minor = u.customerPaid.minor;
    extra.customer_paid_currency = u.customerPaid.currency;
  }
  if (Object.keys(extra).length > 0) await store.update(ctx, id, extra);
  review = await intentReview(ctx, current, u, transition, target, review);
  if (review !== '') await store.flagReview(ctx, id, review);

  let history = 0n;
  let recorded = false;
  if (transition || refundProgress) {
    const to = transition ? target : current.status;
    let note: string | null = null;
    if (u.note !== null && review !== '') note = u.note + '; ' + review;
    else if (u.note !== null) note = u.note;
    else if (review !== '') note = review;
    history = await store.recordEvent(ctx, id, from, to, u.source, u.rawStatus, note, u.payload ?? null);
    recorded = true;
  }
  const payment = await reload();
  if (recorded) {
    const amount = refundDelta > 0n ? { minor: refundDelta, currency: current.amount.currency } : null;
    await out.statusChanged(ctx, payment, current.status, u.source, amount, null, history);
    if (review !== '') await out.review(ctx, payment, review, history);
  } else if (review !== '') {
    // Flagged without a status change: the history records why, and the review is announced.
    history = await store.recordEvent(ctx, id, from, current.status, u.source, u.rawStatus, review, u.payload ?? null);
    await out.review(ctx, payment, review, history);
  }
  return [{ payment, changed: transition, mismatch: false }, out];
}

/** An ISO 3166-1 alpha-2 code upper-cased ('' when it isn't one). */
export function normalizeCountry(value: string): string {
  const code = value.trim().toUpperCase();
  return /^[A-Z]{2}$/.test(code) ? code : '';
}
