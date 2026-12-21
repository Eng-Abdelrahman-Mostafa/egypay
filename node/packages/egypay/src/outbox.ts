/**
 * The transactional outbox: events are written in the transaction that changed the payment and
 * delivered once it committed; a failed delivery is retried by deliverOutbox.
 */
import { AmountMismatch, PaymentNeedsReview, Pending, listenerError } from './events.js';
import { type Ctx } from './gateway/ctx.js';
import { errNotFound } from './gateway/errors.js';
import { JsonNumber } from './gateway/json.js';
import { type Money, parseCurrency } from './gateway/money.js';
import { type Owner } from './gateway/scope.js';
import { type Status, parseStatus } from './gateway/status.js';
import type { Payments, Update } from './payments.js';
import { statusUpdate } from './payments.js';
import { withTenant } from './scope.js';
import * as store from './store/store.js';
import type { OutboxEntry, PaymentRefund, PaymentTransaction, Source } from './store/store.js';

/** An outbox row claimed this long ago by a worker that never finished is claimed again. */
const outboxStaleSeconds = 300;

/** An outbox row that failed this many deliveries stops being retried. */
const outboxMaxAttempts = 25;

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/** The outbox rows a transaction wrote, to deliver once it committed. */
export class OutboxRows {
  readonly ids: bigint[] = [];

  async write(ctx: Ctx, payment: PaymentTransaction, kind: string, dedupeKey: string, payload: Record<string, unknown>): Promise<void> {
    const id = await store.insertOutbox(ctx, payment.tenantId, payment.id, kind, dedupeKey, payload);
    if (id !== null) this.ids.push(id);
  }

  async statusChanged(
    ctx: Ctx,
    payment: PaymentTransaction,
    from: Status,
    source: Source,
    refunded: Money | null,
    refundReference: string | null,
    history: bigint,
  ): Promise<void> {
    await this.write(ctx, payment, 'status_changed', `change:${history}`, {
      from,
      to: payment.status,
      source,
      refunded_minor: refunded === null ? null : refunded.minor,
      refund_reference: refundReference,
    });
    await this.mirror(ctx, payment, history);
  }

  async mirror(ctx: Ctx, payment: PaymentTransaction, history: bigint): Promise<void> {
    if (payment.beneficiaryId === '' || store.isMirror(payment)) return;
    await this.write(ctx, payment, 'mirror', `mirror:${history}`, { beneficiary_id: payment.beneficiaryId });
  }

  async mismatch(ctx: Ctx, payment: PaymentTransaction, u: Update, history: bigint): Promise<void> {
    await this.write(ctx, payment, 'amount_mismatch', `mismatch:${history}`, {
      received_minor: u.amount === null ? null : u.amount.minor,
      received_currency: u.amount === null ? null : u.amount.currency,
      reported_status: u.status,
      source: u.source,
    });
  }

  async review(ctx: Ctx, payment: PaymentTransaction, reason: string, history: bigint): Promise<void> {
    await this.write(ctx, payment, 'needs_review', `review:${history}`, { reason });
  }
}

/**
 * Deliver the rows a committed transaction wrote; a failed delivery stays pending for
 * deliverOutbox. Inside a caller's transaction the rows are delivered once it commits (and
 * never when it rolls back, which removes them).
 */
export async function deliver(p: Payments, ctx: Ctx, owner: Owner, o: OutboxRows): Promise<void> {
  if (o.ids.length === 0) return;
  const sctx = p.in(ctx, owner);
  if (store.inTransaction(sctx)) {
    try {
      await store.dbOf(sctx).afterCommit(() => deliverNow(p, ctx, owner, o));
    } catch (error) {
      p.egypay().log().error('egypay could not defer an outbox delivery', { owner, error: messageOf(error) });
    }
    return;
  }
  await deliverNow(p, ctx, owner, o);
}

async function deliverNow(p: Payments, ctx: Ctx, owner: Owner, o: OutboxRows): Promise<void> {
  for (const id of o.ids) {
    try {
      await deliverOne(p, ctx, owner, id);
    } catch (error) {
      p.egypay().log().error('egypay could not deliver an outbox row', { owner, outbox: String(id), error: messageOf(error) });
    }
  }
}

async function deliverOne(p: Payments, ctx: Ctx, owner: Owner, id: bigint): Promise<boolean> {
  const sctx = p.in(ctx, owner);
  const entry = await store.claimOutbox(sctx, id, outboxStaleSeconds);
  if (entry === null) return false;
  let deliveryError: unknown = null;
  try {
    await dispatchEntry(p, ctx, entry);
  } catch (error) {
    deliveryError = error;
  }
  await store.finishOutbox(sctx, id, deliveryError === null ? null : messageOf(deliveryError), outboxMaxAttempts);
  if (deliveryError !== null) {
    p.egypay().log().warn('egypay outbox delivery failed; it will be retried', {
      outbox: String(id),
      kind: entry.kind,
      error: messageOf(deliveryError),
    });
  }
  return deliveryError === null;
}

function payloadText(payload: Record<string, unknown>, key: string): string | undefined {
  const v = payload[key];
  return typeof v === 'string' ? v : undefined;
}

function payloadInt(payload: Record<string, unknown>, key: string): bigint | undefined {
  const v = payload[key];
  if (v instanceof JsonNumber) {
    try {
      return BigInt(v.text);
    } catch {
      return undefined;
    }
  }
  if (typeof v === 'bigint') return v;
  if (typeof v === 'number' && Number.isFinite(v)) return BigInt(Math.trunc(v));
  return undefined;
}

function statusOr(text: string | undefined, fallback: Status): Status {
  if (text === undefined) return fallback;
  try {
    return parseStatus(text);
  } catch {
    return fallback;
  }
}

async function dispatchEntry(p: Payments, ctx: Ctx, entry: OutboxEntry): Promise<void> {
  const owner: Owner = entry.tenantId;
  const sctx = p.in(ctx, owner);
  const payload = store.outboxPayload(entry);
  const found = await store.findId(sctx, entry.paymentTransactionId);
  if (found === null) throw errNotFound(`payment #${entry.paymentTransactionId}`);
  const payment: PaymentTransaction = { ...found };
  const events = new Pending();
  switch (entry.kind) {
    case 'status_changed': {
      const from = statusOr(payloadText(payload, 'from'), payment.status);
      // The event describes this change, even if the payment moved on since.
      payment.status = statusOr(payloadText(payload, 'to'), payment.status);
      const source = store.parseSource(payloadText(payload, 'source') ?? '') ?? 'manual';
      const minor = payloadInt(payload, 'refunded_minor');
      const refunded: Money | null = minor === undefined ? null : { minor, currency: payment.amount.currency };
      let refund: PaymentRefund | null = null;
      const reference = payloadText(payload, 'refund_reference');
      if (reference !== undefined) refund = await store.findRefund(sctx, entry.tenantId, reference);
      events.statusChanged(payment, from, source, refunded, refund);
      break;
    }
    case 'amount_mismatch': {
      let received: Money | null = null;
      const minor = payloadInt(payload, 'received_minor');
      const code = payloadText(payload, 'received_currency');
      if (minor !== undefined && code !== undefined) received = { minor, currency: parseCurrency(code) };
      const reported = statusOr(payloadText(payload, 'reported_status'), 'pending');
      const source = store.parseSource(payloadText(payload, 'source') ?? '') ?? 'webhook';
      events.push(new AmountMismatch(payment, payment.amount, received, reported, source));
      break;
    }
    case 'needs_review':
      events.push(new PaymentNeedsReview(payment, payloadText(payload, 'reason') ?? ''));
      break;
    case 'mirror':
      await syncMirror(p, ctx, payment);
      return;
    default:
      p.egypay().log().warn('egypay skipped an unknown outbox row', { kind: entry.kind });
      return;
  }
  const e = p.egypay();
  const error = listenerError(
    await events.dispatch(
      withTenant(ctx, owner),
      (c, event) => e.dispatch(event, c),
      (err) => e.log().error('an egypay event listener failed', { error: messageOf(err) }),
    ),
  );
  if (error !== null) throw error;
}

/**
 * Copy a payment the central application collected on a tenant's behalf into the tenant's
 * records (the tenant sees it, and its events, as its own).
 */
async function syncMirror(p: Payments, ctx: Ctx, central: PaymentTransaction): Promise<void> {
  if (central.beneficiaryId === '') return;
  const tenant: Owner = central.beneficiaryId;
  const tctx = p.in(ctx, tenant);
  let mirror = await store.findMirror(tctx, tenant, central.reference);
  if (mirror === null) {
    await store.insertMirror(tctx, tenant, central);
    mirror = await store.findMirror(tctx, tenant, central.reference);
    if (mirror === null) throw errNotFound('mirror of `' + central.reference + '`');
  }
  const u = statusUpdate(central.status, 'mirror');
  u.refunded = central.refunded;
  u.transactionId = central.transactionId;
  u.providerReference = central.providerReference;
  u.method = central.method;
  u.note = 'collected by the central application as ' + central.reference;
  await p.apply(ctx, tenant, mirror.id, u);
}

/**
 * Deliver the service owner's events whose delivery failed (rows last touched more than
 * olderThanMs ago, at most limit); how many rows it tried and delivered.
 */
export async function deliverOutbox(p: Payments, ctx: Ctx, olderThanMs: number, limit: number): Promise<{ tried: number; delivered: number }> {
  const owner = p.owner(ctx);
  const before = new Date(store.now(ctx).getTime() - olderThanMs);
  const rows = await store.pendingOutbox(p.in(ctx, owner), owner, before, limit);
  let delivered = 0;
  for (const row of rows) {
    try {
      if (await deliverOne(p, ctx, owner, row.id)) delivered++;
    } catch {
      // counted as not delivered
    }
  }
  return { tried: rows.length, delivered };
}
