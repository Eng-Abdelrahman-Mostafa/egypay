/**
 * Payouts: sending money out (a seller's earnings, a refund to a wallet).
 *
 * PayoutGateway is the driver interface; FakePayouts is the only built-in driver. No Egyptian
 * gateway publishes a payout API whose request and callback signatures can be verified against
 * official code, so egypay ships no real payout driver yet: implement the interface for your
 * provider and register it with Egypay.extendPayouts.
 *
 * Payouts stores every payout (payment_payouts) under an idempotency key before calling the
 * provider, so a retried request never pays twice, and keeps the destination encrypted with the
 * application key.
 */
import { toBigInt, toDate, toText } from './db/database.js';
import { newReference } from './gateway/checkout.js';
import type { DriverConfig } from './gateway/config.js';
import { type Ctx, background } from './gateway/ctx.js';
import { EgypayError, errConfig, errIdempotencyConflict, errInvalidRequest, errNotFound } from './gateway/errors.js';
import { type Money, money, moneyString, parseCurrency } from './gateway/money.js';
import type { Owner } from './gateway/scope.js';
import type { Payments } from './payments.js';
import * as store from './store/store.js';

/** The destination's last four characters after an ellipsis. */
export function destinationHint(destination: string): string {
  const chars = Array.from(destination);
  return '…' + chars.slice(Math.max(chars.length - 4, 0)).join('');
}

/** Where a payout goes. */
export class PayoutRequest {
  constructor(
    readonly amount: Money,
    /** wallet, bank, card, instapay, … (the driver decides what it accepts). */
    public method: string,
    /** The recipient's account: wallet number, IBAN, card token. Stored encrypted. */
    public destination: string,
    /** The same key returns the first payout. */
    public idempotency_key: string,
    public recipient_name: string | null = null,
    /** Driver-specific fields (bank code, …). */
    public options: Record<string, unknown> = {},
  ) {}

  /** Set the recipient's name. */
  withRecipientName(name: string): this {
    this.recipient_name = name;
    return this;
  }

  /** The request with its destination masked. */
  toString(): string {
    return `PayoutRequest{amount: ${moneyString(this.amount)}, method: ${this.method}, destination: ${destinationHint(this.destination)}, idempotency_key: ${this.idempotency_key}}`;
  }

  [Symbol.for('nodejs.util.inspect.custom')](): string {
    return this.toString();
  }
}

/** A payout of amount by method to destination, idempotent on key. */
export function newPayoutRequest(amount: Money, method: string, destination: string, key: string): PayoutRequest {
  return new PayoutRequest(amount, method, destination, key);
}

/** A payout's state at the provider. */
export type PayoutStatus = 'pending' | 'succeeded' | 'failed';

/** Accepted, not finished. */
export const PayoutPending: PayoutStatus = 'pending';
/** The money arrived. */
export const PayoutSucceeded: PayoutStatus = 'succeeded';
/** Refused or reversed. */
export const PayoutFailed: PayoutStatus = 'failed';

/** A stored status (anything unknown is pending). */
export function parsePayoutStatus(value: string): PayoutStatus {
  if (value === 'succeeded' || value === 'failed') return value;
  return 'pending';
}

/** What a payout driver reports. */
export interface PayoutResult {
  status: PayoutStatus;
  /** The provider's id for the transfer. */
  providerReference: string | null;
  /** The provider's answer, redacted. */
  raw: unknown;
}

/** A payout provider. */
export interface PayoutGateway {
  /** The driver name. */
  name(): string;
  /** Send money; reference is egypay's unique reference for this payout (send it as the provider's merchant transfer id so a retry is recognised). */
  send(ctx: Ctx, config: DriverConfig, reference: string, request: PayoutRequest): Promise<PayoutResult>;
  /** Ask the provider for a payout's state. */
  status(ctx: Ctx, config: DriverConfig, reference: string, providerReference: string | null): Promise<PayoutResult>;
}

/** A payout FakePayouts sent. */
export interface SentPayout {
  reference: string;
  request: PayoutRequest;
}

/** An in-memory payout driver for tests. */
export class FakePayouts implements PayoutGateway {
  #sent: SentPayout[] = [];
  #statuses = new Map<string, PayoutStatus>();
  #failNext: unknown = null;

  /** Make the next call fail with error. */
  failNext(error: unknown): void {
    this.#failNext = error;
  }

  /** Make status checks (and sends) of reference report status. */
  setStatus(reference: string, status: PayoutStatus): void {
    this.#statuses.set(reference, status);
  }

  /** The payouts sent. */
  sent(): SentPayout[] {
    return [...this.#sent];
  }

  name(): string {
    return 'fake';
  }

  #take(): void {
    const error = this.#failNext;
    this.#failNext = null;
    if (error !== null && error !== undefined) throw error;
  }

  #status(reference: string): PayoutStatus {
    return this.#statuses.get(reference) ?? 'pending';
  }

  async send(_ctx: Ctx, _config: DriverConfig, reference: string, request: PayoutRequest): Promise<PayoutResult> {
    this.#take();
    const copied = new PayoutRequest(
      request.amount,
      request.method,
      request.destination,
      request.idempotency_key,
      request.recipient_name,
      { ...request.options },
    );
    this.#sent.push({ reference, request: copied });
    const status = this.#status(reference);
    return { status, providerReference: 'fake_payout_' + reference, raw: { status } };
  }

  async status(_ctx: Ctx, _config: DriverConfig, reference: string, _providerReference: string | null): Promise<PayoutResult> {
    this.#take();
    return { status: this.#status(reference), providerReference: null, raw: null };
  }
}

/** A fresh fake. */
export function newFakePayouts(): FakePayouts {
  return new FakePayouts();
}

/** @internal The built-in payout drivers. */
export function builtInPayouts(): PayoutGateway[] {
  return [new FakePayouts()];
}

/** A stored payout (a payment_payouts row). The destination is never serialized. */
export class Payout {
  constructor(
    readonly id: bigint,
    /** The owner ('' for central). */
    readonly tenantId: string,
    /** The gateway config name. */
    readonly provider: string,
    /** egypay's reference (po_…). */
    readonly reference: string,
    readonly idempotencyKey: string,
    readonly amountMinor: bigint,
    readonly currency: string,
    readonly method: string,
    /** The destination, encrypted (not serialized). */
    readonly destination: string,
    /** A masked destination for display (…1234). */
    readonly destinationHint: string | null,
    /** pending, succeeded or failed. */
    readonly status: string,
    readonly providerReference: string | null,
    /** The provider's answer. */
    readonly raw: string | null,
    readonly lastError: string | null,
    readonly completedAt: Date | null,
    readonly createdAt: Date | null,
    readonly updatedAt: Date | null,
  ) {}

  /** The payout's amount. */
  amount(): Money {
    return money(this.amountMinor, parseCurrency(this.currency));
  }

  /** The payout's status. */
  payoutStatus(): PayoutStatus {
    return parsePayoutStatus(this.status);
  }

  /** The payout as JSON (no destination). */
  toJSON(): Record<string, unknown> {
    const at = (d: Date | null) => (d === null ? null : store.rfc3339Nano(d));
    return {
      id: Number(this.id),
      tenant_id: this.tenantId,
      provider: this.provider,
      reference: this.reference,
      idempotency_key: this.idempotencyKey,
      amount_minor: Number(this.amountMinor),
      currency: this.currency,
      method: this.method,
      destination_hint: this.destinationHint,
      status: this.status,
      provider_reference: this.providerReference,
      raw: this.raw,
      last_error: this.lastError,
      completed_at: at(this.completedAt),
      created_at: at(this.createdAt),
      updated_at: at(this.updatedAt),
    };
  }

  [Symbol.for('nodejs.util.inspect.custom')](): string {
    return `Payout{reference: ${this.reference}, status: ${this.status}, destination: [redacted]}`;
  }
}

function payoutOf(row: Record<string, unknown>): Payout {
  return new Payout(
    toBigInt(row.id),
    toText(row.tenant_id) ?? '',
    toText(row.provider) ?? '',
    toText(row.reference) ?? '',
    toText(row.idempotency_key) ?? '',
    toBigInt(row.amount_minor),
    toText(row.currency) ?? '',
    toText(row.method) ?? '',
    toText(row.destination) ?? '',
    toText(row.destination_hint),
    toText(row.status) ?? '',
    toText(row.provider_reference),
    toText(row.raw),
    toText(row.last_error),
    toDate(row.completed_at),
    toDate(row.created_at),
    toDate(row.updated_at),
  );
}

const wrapped = async <T>(fn: () => Promise<T>): Promise<T> => {
  try {
    return await fn();
  } catch (error) {
    throw store.wrapError(error);
  }
};

function isAmbiguous(error: unknown): boolean {
  return error instanceof EgypayError && error.isAmbiguous();
}

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/** Stored, idempotent payouts for one scope. */
export class Payouts {
  constructor(readonly payments: Payments) {}

  async #findBy(ctx: Ctx, owner: Owner, column: string, value: string): Promise<Payout | null> {
    const sctx = this.payments.in(ctx, owner);
    const row = await wrapped(() => store.dbOf(sctx).table(store.Payouts).where('tenant_id', owner).where(column, value).first());
    return row ? payoutOf(row as Record<string, unknown>) : null;
  }

  /** The payout with an egypay reference (null when there is none). */
  find(reference: string, ctx: Ctx = background): Promise<Payout | null> {
    return this.#findBy(ctx, this.payments.owner(ctx), 'reference', reference);
  }

  async #findOrFail(ctx: Ctx, reference: string): Promise<Payout> {
    const payout = await this.find(reference, ctx);
    if (payout === null) throw errNotFound('payout `' + reference + '`');
    return payout;
  }

  /**
   * Send a payout through provider. The same idempotency key returns the first payout without
   * calling the provider again (a different amount, currency or destination is
   * idempotency_conflict). A provider error that leaves the outcome unknown keeps the payout
   * pending for sync (and is thrown); a clear refusal marks it failed.
   */
  async send(provider: string, request: PayoutRequest, ctx: Ctx = background): Promise<Payout> {
    if (request.amount.minor <= 0n) throw errInvalidRequest('a payout must be positive');
    if (request.idempotency_key === '' || request.destination === '') {
      throw errInvalidRequest('a payout needs a destination and an idempotency key');
    }
    const p = this.payments;
    const owner = p.owner(ctx);
    const driver = await p.driverFor(owner, provider, ctx);
    const config = driver.config();
    const g = p.egypay().payoutGateway(config.driver);
    const crypt = p.egypay().encrypter();

    const conflict = (existing: Payout): Payout => {
      let same: string | null = null;
      try {
        same = crypt.decryptString(existing.destination);
      } catch {
        same = null;
      }
      if (existing.amountMinor !== request.amount.minor || existing.currency !== request.amount.currency || same === null || same !== request.destination) {
        throw errIdempotencyConflict(request.idempotency_key);
      }
      return existing;
    };
    const existing = await this.#findBy(ctx, owner, 'idempotency_key', request.idempotency_key);
    if (existing !== null) return conflict(existing);

    // As every provider call: refused inside a database transaction, before anything is
    // stored, so a refused send leaves no payout behind.
    driver.outside();
    const reference = 'po_' + newReference().slice(4);
    let destination: string;
    try {
      destination = crypt.encryptString(request.destination);
    } catch (error) {
      throw errConfig(`cannot encrypt a payout destination: ${messageOf(error)}`);
    }
    const sctx = p.in(ctx, owner);
    const at = store.now(sctx);
    const inserted = await wrapped(() =>
      store.dbOf(sctx).insertOrIgnore(store.Payouts, {
        tenant_id: owner,
        provider,
        reference,
        idempotency_key: request.idempotency_key,
        amount_minor: request.amount.minor,
        currency: request.amount.currency,
        method: request.method,
        destination,
        destination_hint: destinationHint(request.destination),
        status: PayoutPending,
        created_at: at,
        updated_at: at,
      }),
    );
    if (Number(inserted) === 0) {
      // Lost a race on the idempotency key.
      const raced = await this.#findBy(ctx, owner, 'idempotency_key', request.idempotency_key);
      if (raced === null) throw errIdempotencyConflict(request.idempotency_key);
      return conflict(raced);
    }

    let result: PayoutResult | null = null;
    let sendError: unknown = null;
    try {
      result = await g.send(ctx, config, reference, request);
    } catch (error) {
      sendError = error;
    }
    const values: store.Values = {};
    let finished = false;
    if (result !== null) {
      values.status = result.status;
      values.provider_reference = result.providerReference;
      values.raw = store.jsonText(result.raw);
      finished = result.status !== PayoutPending;
    } else if (isAmbiguous(sendError)) {
      values.last_error = messageOf(sendError);
    } else {
      values.status = PayoutFailed;
      values.last_error = messageOf(sendError);
    }
    await this.#update(ctx, owner, reference, values, finished);
    if (result === null) throw sendError;
    return this.#findOrFail(ctx, reference);
  }

  /** Change a payout that is still pending (a finished payout never changes again). */
  async #update(ctx: Ctx, owner: Owner, reference: string, values: store.Values, finished: boolean): Promise<void> {
    const sctx = this.payments.in(ctx, owner);
    const at = store.now(sctx);
    if (finished) values.completed_at = at;
    values.updated_at = at;
    const db = store.dbOf(sctx);
    await wrapped(() =>
      db.update(db.table(store.Payouts).where('tenant_id', owner).where('reference', reference).where('status', PayoutPending), values),
    );
  }

  /** Ask the provider for a pending payout's state and record it (a finished payout never changes again). */
  async sync(reference: string, ctx: Ctx = background): Promise<Payout> {
    const payout = await this.#findOrFail(ctx, reference);
    if (payout.payoutStatus() !== PayoutPending) return payout;
    const p = this.payments;
    const owner = p.owner(ctx);
    const driver = await p.driverFor(owner, payout.provider, ctx);
    const g = p.egypay().payoutGateway(driver.config().driver);
    driver.outside();
    const result = await g.status(ctx, driver.config(), payout.reference, payout.providerReference);
    await this.#update(ctx, owner, reference, { status: result.status, raw: store.jsonText(result.raw) }, result.status !== PayoutPending);
    return this.#findOrFail(ctx, reference);
  }
}
