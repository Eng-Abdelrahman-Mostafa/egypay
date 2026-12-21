/**
 * egypay's persistence: the payment tables' rows and the operations the payment service runs on
 * them.
 *
 * Every function runs its queries on the database ctx carries (`ctx.db`); inside
 * {@link transaction} the queries join the transaction. Every timestamp is taken from `now(ctx)`,
 * so a test clock moves the whole store.
 */
import type { Knex } from 'knex';
import { inTransaction as dbInTransaction } from '../db/context.js';
import { type Database, timestampText, toBigInt, toBigIntOrNull, toBool, toDate, toText, wrap } from '../db/database.js';
import { type Action, actionLink, jsonSafeInteger, parseAction } from '../gateway/checkout.js';
import { type Ctx, now as ctxNow } from '../gateway/ctx.js';
import { EgypayError, errFramework, errNotFound } from '../gateway/errors.js';
import type { CardToken, Completion, Dispute, PaymentRef, WebhookEvent, WebhookKind } from '../gateway/gateway.js';
import { JsonNumber, decodeJson, encodeJson, isObject, toBigIntValue, toValue } from '../gateway/json.js';
import { type Method, methodJson, parseMethod } from '../gateway/method.js';
import { type Money, moneyDecimal, moneyFromJson, parseCurrency } from '../gateway/money.js';
import type { Owner } from '../gateway/scope.js';
import { type Status, parseStatus } from '../gateway/status.js';

/** The payment tables. */
export const Transactions = 'payment_transactions';
export const Events = 'payment_transaction_events';
export const Refunds = 'payment_refunds';
export const Receipts = 'payment_webhook_receipts';
export const Outbox = 'payment_outbox';
export const Intents = 'payment_intents';
export const SavedCards = 'payment_saved_cards';
export const Payouts = 'payment_payouts';

/** How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy). */
export const ATTEMPTS = 8;

/** Column values to write. */
export type Values = Record<string, unknown>;

/** A bigint bound as a query value (the drivers take bigints; Knex's types don't list them). */
export function idParam(id: bigint): Knex.Value {
  return id as unknown as Knex.Value;
}

/** The database ctx carries. */
export function dbOf(ctx: Ctx): Database {
  if (ctx.db === undefined) throw errFramework('egypay has no database connection');
  return ctx.db;
}

/** The store's clock: `now(ctx)`. */
export function now(ctx: Ctx): Date {
  return ctxNow(ctx);
}

/** Whether ctx runs inside a database transaction (provider calls are refused there). */
export function inTransaction(ctx: Ctx): boolean {
  return ctx.db !== undefined ? ctx.db.inTransaction() : dbInTransaction();
}

/**
 * Run fn in a transaction on ctx's database; queries made in fn join it. A transaction the
 * database cancels runs again from the start (up to {@link ATTEMPTS} times); nested, fn runs once
 * as a savepoint and the outermost transaction retries.
 */
export async function transaction<T>(ctx: Ctx, fn: () => Promise<T>): Promise<T> {
  try {
    return await dbOf(ctx).transaction(fn);
  } catch (error) {
    throw wrapError(error);
  }
}

/** A database error as a gateway `database` error (egypay errors pass through). */
export function wrapError(error: unknown): EgypayError {
  return wrap(error);
}

/** The JSON text of value (null for null or undefined). */
export function jsonText(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  return encodeJson(value);
}

/** A stored JSON column decoded (null when empty or not JSON). pg/mysql json columns arrive parsed. */
export function decodeStored(value: unknown): unknown {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string' || Buffer.isBuffer(value)) {
    const text = typeof value === 'string' ? value : value.toString('utf8');
    if (text === '') return null;
    try {
      return decodeJson(text);
    } catch {
      return null;
    }
  }
  return toValue(value);
}

const opt = <T>(value: T | null | undefined): T | null => (value === undefined ? null : value);

/** Where a status change came from. */
export type Source = 'checkout' | 'webhook' | 'inquiry' | 'refund' | 'void' | 'capture' | 'cancel' | 'manual' | 'mirror';

export const sources: readonly Source[] = ['checkout', 'webhook', 'inquiry', 'refund', 'void', 'capture', 'cancel', 'manual', 'mirror'];

/** Parse a source name. */
export function parseSource(value: string): Source | undefined {
  return (sources as readonly string[]).includes(value) ? (value as Source) : undefined;
}

// ---------------------------------------------------------------------------------------------
// Transactions

/** A stored payment (a payment_transactions row). */
export interface PaymentTransaction {
  id: bigint;
  tenantId: string;
  provider: string;
  driver: string;
  reference: string;
  providerReference: string | null;
  transactionId: string | null;
  idempotencyKey: string | null;
  amount: Money;
  refunded: Money;
  status: Status;
  rawStatus: string | null;
  method: Method | null;
  description: string | null;
  action: Action | null;
  customer: unknown;
  metadata: Record<string, unknown>;
  rawRequest: unknown;
  rawResponse: unknown;
  lastError: string | null;
  authorizedAt: Date | null;
  paidAt: Date | null;
  failedAt: Date | null;
  refundedAt: Date | null;
  voidedAt: Date | null;
  expiredAt: Date | null;
  cancelledAt: Date | null;
  createdAt: Date | null;
  updatedAt: Date | null;
  intentId: bigint | null;
  collector: string;
  beneficiaryId: string;
  mirrorOf: string | null;
  needsReview: boolean;
  reviewReason: string | null;
  paid: Money | null;
  baseAmount: Money | null;
  fxQuoteId: bigint | null;
  routingRule: string | null;
  settled: Money | null;
  payerCountry: string | null;
  customerPaid: Money | null;
  completionRequestedAt: Date | null;
  fingerprint: string | null;
}

function moneyOf(minor: unknown, currency: unknown): Money | null {
  if (minor === null || minor === undefined || currency === null || currency === undefined) return null;
  try {
    return { minor: toBigInt(minor), currency: parseCurrency(String(currency)) };
  } catch {
    return null;
  }
}

function storedMethod(value: unknown): Method | null {
  const decoded = decodeStored(value);
  if (decoded === null) return null;
  try {
    return parseMethod(decoded);
  } catch {
    return null;
  }
}

function storedAction(value: unknown): Action | null {
  const decoded = decodeStored(value);
  if (decoded === null) return null;
  try {
    return parseAction(decoded);
  } catch {
    return null;
  }
}

/** A payment_transactions row as a payment. */
export function paymentOf(row: Record<string, unknown>): PaymentTransaction {
  let currency: string;
  try {
    currency = parseCurrency(String(row.currency ?? ''));
  } catch (error) {
    throw error instanceof EgypayError ? error : errFramework(String(error));
  }
  let status: Status;
  try {
    status = parseStatus(String(row.status ?? ''));
  } catch {
    throw errFramework(`unknown stored payment status \`${String(row.status)}\``);
  }
  const metadata = decodeStored(row.metadata);
  const paidMinor = toBigIntOrNull(row.paid_minor);
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    provider: toText(row.provider) ?? '',
    driver: toText(row.driver) ?? '',
    reference: toText(row.reference) ?? '',
    providerReference: toText(row.provider_reference),
    transactionId: toText(row.transaction_id),
    idempotencyKey: toText(row.idempotency_key),
    amount: { minor: toBigInt(row.amount_minor), currency },
    refunded: { minor: toBigInt(row.refunded_minor), currency },
    status,
    rawStatus: toText(row.raw_status),
    method: storedMethod(row.method),
    description: toText(row.description),
    action: storedAction(row.action),
    customer: decodeStored(row.customer),
    metadata: isObject(metadata) ? (metadata as Record<string, unknown>) : {},
    rawRequest: decodeStored(row.raw_request),
    rawResponse: decodeStored(row.raw_response),
    lastError: toText(row.last_error),
    authorizedAt: toDate(row.authorized_at),
    paidAt: toDate(row.paid_at),
    failedAt: toDate(row.failed_at),
    refundedAt: toDate(row.refunded_at),
    voidedAt: toDate(row.voided_at),
    expiredAt: toDate(row.expired_at),
    cancelledAt: toDate(row.cancelled_at),
    createdAt: toDate(row.created_at),
    updatedAt: toDate(row.updated_at),
    intentId: toBigIntOrNull(row.intent_id),
    collector: toText(row.collector) ?? '',
    beneficiaryId: toText(row.beneficiary_id) ?? '',
    mirrorOf: toText(row.mirror_of),
    needsReview: toBool(row.needs_review),
    reviewReason: toText(row.review_reason),
    paid: paidMinor === null ? null : { minor: paidMinor, currency },
    baseAmount: moneyOf(row.base_amount_minor, row.base_currency),
    fxQuoteId: toBigIntOrNull(row.fx_quote_id),
    routingRule: toText(row.routing_rule),
    settled: moneyOf(row.settled_minor, row.settled_currency),
    payerCountry: toText(row.payer_country),
    customerPaid: moneyOf(row.customer_paid_minor, row.customer_paid_currency),
    completionRequestedAt: toDate(row.completion_requested_at),
    fingerprint: toText(row.fingerprint),
  };
}

/** Whether the row mirrors a payment the central application collected. */
export function isMirror(p: PaymentTransaction): boolean {
  return p.collector !== '';
}

/** The row's owner ('' for central). */
export function ownerOfPayment(p: PaymentTransaction): Owner {
  return p.tenantId;
}

/** What can still be refunded (amount minus refunded, never negative). */
export function refundable(p: PaymentTransaction): Money {
  const left = p.amount.minor - p.refunded.minor;
  return { minor: left > 0n ? left : 0n, currency: p.amount.currency };
}

/** What a driver needs to act on the payment. */
export function paymentRef(p: PaymentTransaction): PaymentRef {
  const ref: PaymentRef = {
    reference: p.reference,
    provider_reference: p.providerReference,
    transaction_id: p.transactionId,
    amount: p.amount,
    save_card_for: null,
  };
  if (p.metadata.egypay_save_card === true && isObject(p.customer)) {
    const id = (p.customer as Record<string, unknown>).id;
    if (typeof id === 'string' && id !== '') ref.save_card_for = id;
  }
  return ref;
}

/** Go's RFC 3339 with nanoseconds: no fraction when it is zero, trailing zeros trimmed. */
export function rfc3339Nano(at: Date): string {
  const iso = at.toISOString();
  const [head, fraction] = iso.slice(0, -1).split('.');
  const trimmed = (fraction ?? '').replace(/0+$/, '');
  return trimmed === '' ? `${head}Z` : `${head}.${trimmed}Z`;
}

/** The payment as a frontend may see it. */
export function frontend(p: PaymentTransaction): Record<string, unknown> {
  let link: string | null = null;
  let action: unknown = null;
  if (p.action !== null) {
    link = actionLink(p.action) ?? null;
    action = toValue(p.action);
  }
  return {
    reference: p.reference,
    provider: p.provider,
    status: p.status,
    amount: moneyDecimal(p.amount),
    amount_minor: jsonSafeInteger(p.amount.minor),
    refunded_minor: jsonSafeInteger(p.refunded.minor),
    currency: p.amount.currency,
    link,
    action,
    paid_at: p.paidAt === null ? null : rfc3339Nano(p.paidAt),
    needs_review: p.needsReview,
  };
}

/** A payment row to reserve. */
export interface NewTransaction {
  tenantId: string;
  provider: string;
  driver: string;
  reference: string;
  idempotencyKey?: string | null;
  fingerprint: string;
  amount: Money;
  method?: Method | null;
  description?: string | null;
  customer?: unknown;
  metadata?: Record<string, unknown> | null;
  intentId?: bigint | null;
  beneficiaryId: string;
  baseAmount?: Money | null;
  fxQuoteId?: bigint | null;
  routingRule?: string | null;
}

/** Reserve a pending row; null when the reference or idempotency key is already taken. */
export async function insertTransaction(ctx: Ctx, n: NewTransaction): Promise<bigint | null> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const values: Values = {
    tenant_id: n.tenantId,
    provider: n.provider,
    driver: n.driver,
    reference: n.reference,
    idempotency_key: opt(n.idempotencyKey),
    fingerprint: n.fingerprint,
    amount_minor: n.amount.minor,
    refunded_minor: 0n,
    currency: n.amount.currency,
    status: 'pending',
    method: n.method ? jsonText(methodJson(n.method)) : null,
    description: opt(n.description),
    customer: jsonText(n.customer),
    metadata: jsonText(n.metadata ?? {}),
    intent_id: opt(n.intentId),
    collector: '',
    beneficiary_id: n.beneficiaryId,
    needs_review: false,
    created_at: at,
    updated_at: at,
  };
  if (n.baseAmount) {
    values.base_amount_minor = n.baseAmount.minor;
    values.base_currency = n.baseAmount.currency;
  }
  if (n.fxQuoteId !== undefined && n.fxQuoteId !== null) values.fx_quote_id = n.fxQuoteId;
  if (n.routingRule !== undefined && n.routingRule !== null) values.routing_rule = n.routingRule;
  try {
    const inserted = await db.insertOrIgnore(Transactions, values);
    if (inserted === 0) return null;
    const row = await db.table(Transactions).where('tenant_id', n.tenantId).where('reference', n.reference).first('id');
    return toBigInt(row?.id);
  } catch (error) {
    throw wrap(error);
  }
}

async function first(q: Knex.QueryBuilder): Promise<PaymentTransaction | null> {
  let row: Record<string, unknown> | undefined;
  try {
    row = await q.first();
  } catch (error) {
    throw wrap(error);
  }
  return row ? paymentOf(row) : null;
}

/** The payment of owner tenantId with reference (null when there is none). */
export function find(ctx: Ctx, tenantId: string, reference: string): Promise<PaymentTransaction | null> {
  return first(dbOf(ctx).table(Transactions).where('tenant_id', tenantId).where('reference', reference));
}

/** The payment with id (null when there is none). */
export function findId(ctx: Ctx, id: bigint): Promise<PaymentTransaction | null> {
  return first(dbOf(ctx).table(Transactions).where('id', idParam(id)));
}

/** Read the payment with id under a row lock (call it inside {@link transaction}). */
export async function lock(ctx: Ctx, id: bigint): Promise<PaymentTransaction> {
  const db = dbOf(ctx);
  const p = await first(db.lockForUpdate(db.table(Transactions).where('id', idParam(id))));
  if (p === null) throw errNotFound(`payment transaction #${id}`);
  return p;
}

/** The payment of owner tenantId with an idempotency key. */
export function findByIdempotencyKey(ctx: Ctx, tenantId: string, key: string): Promise<PaymentTransaction | null> {
  return first(dbOf(ctx).table(Transactions).where('tenant_id', tenantId).where('idempotency_key', key));
}

/**
 * The payment a provider names: by reference, then the provider's payment id, then its
 * transaction id, among owner tenantId's own payments on provider.
 */
export async function findForProvider(
  ctx: Ctx,
  tenantId: string,
  provider: string,
  reference: string | null,
  providerReference: string | null,
  transactionId: string | null,
): Promise<PaymentTransaction | null> {
  const db = dbOf(ctx);
  const tries: Array<[string, string | null]> = [
    ['reference', reference],
    ['provider_reference', providerReference],
    ['transaction_id', transactionId],
  ];
  for (const [column, value] of tries) {
    if (value === null || value === '') continue;
    const found = await first(
      db.table(Transactions).where('tenant_id', tenantId).where('provider', provider).where('collector', '').where(column, value),
    );
    if (found !== null) return found;
  }
  return null;
}

/** Update the payment only while its status is still from; false when another writer moved it first. */
export async function updateIfStatus(ctx: Ctx, id: bigint, from: Status, values: Values): Promise<boolean> {
  const db = dbOf(ctx);
  try {
    const n = await db.update(db.table(Transactions).where('id', idParam(id)).where('status', from), { ...values, updated_at: now(ctx) });
    return n === 1;
  } catch (error) {
    throw wrap(error);
  }
}

/** Claim the right to ask the provider to complete an open payment (once per staleSeconds). */
export async function claimCompletion(ctx: Ctx, id: bigint, staleSeconds: number): Promise<boolean> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const stale = new Date(at.getTime() - staleSeconds * 1000);
  try {
    const n = await db.update(
      db
        .table(Transactions)
        .where('id', idParam(id))
        .whereIn('status', ['pending', 'requires_action'])
        .where((q) => q.whereNull('completion_requested_at').orWhere('completion_requested_at', '<', timestampText(stale))),
      { completion_requested_at: at, updated_at: at },
    );
    return n === 1;
  } catch (error) {
    throw wrap(error);
  }
}

/** Update the payment (and its updated_at). */
export async function update(ctx: Ctx, id: bigint, values: Values = {}): Promise<void> {
  const db = dbOf(ctx);
  try {
    await db.update(db.table(Transactions).where('id', idParam(id)), { ...values, updated_at: now(ctx) });
  } catch (error) {
    throw wrap(error);
  }
}

/** Remove the payment and its history. */
export async function remove(ctx: Ctx, id: bigint): Promise<void> {
  const db = dbOf(ctx);
  try {
    await db.table(Events).where('payment_transaction_id', idParam(id)).delete();
    await db.table(Transactions).where('id', idParam(id)).delete();
  } catch (error) {
    throw wrap(error);
  }
}

/** Remove the payment that holds an idempotency key. */
export async function removeByIdempotencyKey(ctx: Ctx, tenantId: string, key: string): Promise<void> {
  const p = await findByIdempotencyKey(ctx, tenantId, key);
  if (p !== null) await remove(ctx, p.id);
}

/** Move the payment's updated_at to now. */
export function touch(ctx: Ctx, id: bigint): Promise<void> {
  return update(ctx, id);
}

/** Mark the payment for a person to look at. */
export function flagReview(ctx: Ctx, id: bigint, reason: string): Promise<void> {
  return update(ctx, id, { needs_review: true, review_reason: reason });
}

/** Open payments last touched before before and created after notBefore (oldest first). */
export async function staleOpen(
  ctx: Ctx,
  before: Date,
  notBefore: Date,
  limit: number,
  tenantId: string | null,
): Promise<PaymentTransaction[]> {
  let q = dbOf(ctx)
    .table(Transactions)
    .whereIn('status', ['pending', 'requires_action'])
    .where('updated_at', '<', timestampText(before))
    .where('created_at', '>', timestampText(notBefore))
    .where('collector', '');
  if (tenantId !== null) q = q.where('tenant_id', tenantId);
  try {
    const rows = (await q.orderBy('updated_at').orderBy('id').limit(limit)) as Record<string, unknown>[];
    return rows.map(paymentOf);
  } catch (error) {
    throw wrap(error);
  }
}

// ---------------------------------------------------------------------------------------------
// History

/** One row of a payment's history. */
export interface TransactionEvent {
  id: bigint;
  tenantId: string;
  paymentTransactionId: bigint;
  fromStatus: string | null;
  toStatus: string;
  source: string;
  rawStatus: string | null;
  note: string | null;
  payload: string | null;
  createdAt: Date | null;
}

function eventOf(row: Record<string, unknown>): TransactionEvent {
  const payload = row.payload;
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    paymentTransactionId: toBigInt(row.payment_transaction_id),
    fromStatus: toText(row.from_status),
    toStatus: toText(row.to_status) ?? '',
    source: toText(row.source) ?? '',
    rawStatus: toText(row.raw_status),
    note: toText(row.note),
    payload: payload === null || payload === undefined ? null : typeof payload === 'string' ? payload : encodeJson(payload),
    createdAt: toDate(row.created_at),
  };
}

/** Append a history row; its id. */
export async function recordEvent(
  ctx: Ctx,
  id: bigint,
  from: Status | null,
  to: Status,
  source: Source,
  rawStatus: string | null,
  note: string | null,
  payload: unknown,
): Promise<bigint> {
  const db = dbOf(ctx);
  try {
    const owner = await db.table(Transactions).where('id', idParam(id)).first('tenant_id');
    await db.table(Events).insert(
      db.prepare({
        tenant_id: toText(owner?.tenant_id) ?? '',
        payment_transaction_id: id,
        from_status: from,
        to_status: to,
        source,
        raw_status: rawStatus,
        note,
        payload: payload === null || payload === undefined ? null : jsonText(payload),
        created_at: now(ctx),
      }),
    );
    const last = await db.table(Events).where('payment_transaction_id', idParam(id)).orderBy('id', 'desc').first('id');
    return toBigInt(last?.id);
  } catch (error) {
    throw wrap(error);
  }
}

/** A payment's history, oldest first. */
export async function history(ctx: Ctx, id: bigint): Promise<TransactionEvent[]> {
  try {
    const rows = (await dbOf(ctx).table(Events).where('payment_transaction_id', idParam(id)).orderBy('id')) as Record<string, unknown>[];
    return rows.map(eventOf);
  } catch (error) {
    throw wrap(error);
  }
}

// ---------------------------------------------------------------------------------------------
// Refunds

/** A refund of a payment (a payment_refunds row). */
export interface PaymentRefund {
  id: bigint;
  paymentTransactionId: bigint;
  tenantId: string;
  refundReference: string;
  idempotencyKey: string | null;
  amountMinor: bigint;
  currency: string;
  status: string;
  reason: string | null;
  providerId: string | null;
  raw: string | null;
  lastError: string | null;
  createdAt: Date | null;
  updatedAt: Date | null;
  baseAmountMinor: bigint | null;
}

function refundOf(row: Record<string, unknown>): PaymentRefund {
  const raw = row.raw;
  return {
    id: toBigInt(row.id),
    paymentTransactionId: toBigInt(row.payment_transaction_id),
    tenantId: toText(row.tenant_id) ?? '',
    refundReference: toText(row.refund_reference) ?? '',
    idempotencyKey: toText(row.idempotency_key),
    amountMinor: toBigInt(row.amount_minor),
    currency: toText(row.currency) ?? '',
    status: toText(row.status) ?? '',
    reason: toText(row.reason),
    providerId: toText(row.provider_id),
    raw: raw === null || raw === undefined ? null : typeof raw === 'string' ? raw : encodeJson(raw),
    lastError: toText(row.last_error),
    createdAt: toDate(row.created_at),
    updatedAt: toDate(row.updated_at),
    baseAmountMinor: toBigIntOrNull(row.base_amount_minor),
  };
}

/** The refund's amount. */
export function refundAmount(r: PaymentRefund): Money {
  return { minor: r.amountMinor, currency: parseCurrency(r.currency) };
}

/** Reserve a pending refund; null when the refund reference is already taken. */
export async function insertRefund(
  ctx: Ctx,
  p: PaymentTransaction,
  refundReference: string,
  idempotencyKey: string | null,
  amount: Money,
  reason: string | null,
): Promise<PaymentRefund | null> {
  const at = now(ctx);
  let inserted: number;
  try {
    inserted = await dbOf(ctx).insertOrIgnore(Refunds, {
      payment_transaction_id: p.id,
      tenant_id: p.tenantId,
      refund_reference: refundReference,
      idempotency_key: idempotencyKey,
      amount_minor: amount.minor,
      currency: amount.currency,
      status: 'pending',
      reason,
      created_at: at,
      updated_at: at,
    });
  } catch (error) {
    throw wrap(error);
  }
  if (inserted === 0) return null;
  return findRefund(ctx, p.tenantId, refundReference);
}

/** Owner tenantId's refund with a refund reference (null when there is none). */
export async function findRefund(ctx: Ctx, tenantId: string, refundReference: string): Promise<PaymentRefund | null> {
  try {
    const row = await dbOf(ctx).table(Refunds).where('tenant_id', tenantId).where('refund_reference', refundReference).first();
    return row ? refundOf(row) : null;
  } catch (error) {
    throw wrap(error);
  }
}

/** A payment's refunds, oldest first. */
export async function refundsOf(ctx: Ctx, paymentId: bigint): Promise<PaymentRefund[]> {
  try {
    const rows = (await dbOf(ctx).table(Refunds).where('payment_transaction_id', idParam(paymentId)).orderBy('id')) as Record<string, unknown>[];
    return rows.map(refundOf);
  } catch (error) {
    throw wrap(error);
  }
}

/** Update a refund (and its updated_at). */
export async function updateRefund(ctx: Ctx, id: bigint, values: Values): Promise<void> {
  const db = dbOf(ctx);
  try {
    await db.update(db.table(Refunds).where('id', idParam(id)), { ...values, updated_at: now(ctx) });
  } catch (error) {
    throw wrap(error);
  }
}

// ---------------------------------------------------------------------------------------------
// Webhook receipts

/** A verified webhook egypay received (a payment_webhook_receipts row). */
export interface WebhookReceipt {
  id: bigint;
  tenantId: string;
  provider: string;
  eventKey: string;
  status: string;
  reference: string | null;
  attempts: bigint;
  event: string;
  lastError: string | null;
  processedAt: Date | null;
  createdAt: Date | null;
  updatedAt: Date | null;
  claimedAt: Date | null;
  format: string | null;
}

function receiptOf(row: Record<string, unknown>): WebhookReceipt {
  const event = row.event;
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    provider: toText(row.provider) ?? '',
    eventKey: toText(row.event_key) ?? '',
    status: toText(row.status) ?? '',
    reference: toText(row.reference),
    attempts: toBigInt(row.attempts),
    event: event === null || event === undefined ? '' : typeof event === 'string' ? event : encodeJson(event),
    lastError: toText(row.last_error),
    processedAt: toDate(row.processed_at),
    createdAt: toDate(row.created_at),
    updatedAt: toDate(row.updated_at),
    claimedAt: toDate(row.claimed_at),
    format: toText(row.format),
  };
}

const textOrNull = (value: unknown): string | null => (typeof value === 'string' ? value : null);

function moneyOrNull(value: unknown): Money | null {
  if (value === null || value === undefined) return null;
  return moneyFromJson(value);
}

function numberOrNull(value: unknown): number | null {
  if (value instanceof JsonNumber) return value.toNumber();
  if (typeof value === 'number') return value;
  return null;
}

function cardOf(value: unknown): CardToken | null {
  if (!isObject(value)) return null;
  return {
    token: textOrNull(value.token) ?? '',
    last_four: textOrNull(value.last_four),
    brand: textOrNull(value.brand),
    expiry_month: numberOrNull(value.expiry_month),
    expiry_year: numberOrNull(value.expiry_year),
    provider_customer: textOrNull(value.provider_customer),
    kind: textOrNull(value.kind) ?? 'card',
  };
}

function disputeOf(value: unknown): Dispute | null {
  if (!isObject(value)) return null;
  return { id: textOrNull(value.id) ?? '', state: textOrNull(value.state) ?? '', reason: textOrNull(value.reason) };
}

/** A webhook event from its stored JSON. */
export function webhookEventFromJson(value: unknown): WebhookEvent {
  if (!isObject(value)) throw errFramework('stored webhook event: not an object');
  try {
    const signed = value.signed_at;
    return {
      provider: textOrNull(value.provider) ?? '',
      kind: (textOrNull(value.kind) ?? 'payment') as WebhookKind,
      reference: textOrNull(value.reference),
      provider_reference: textOrNull(value.provider_reference),
      transaction_id: textOrNull(value.transaction_id),
      status: parseStatus(textOrNull(value.status) ?? ''),
      raw_status: textOrNull(value.raw_status) ?? '',
      amount: moneyOrNull(value.amount),
      method: value.method === null || value.method === undefined ? null : parseMethod(value.method),
      event_key: textOrNull(value.event_key) ?? '',
      signed_at: signed === null || signed === undefined ? null : (toBigIntValue(signed) ?? null),
      card: cardOf(value.card),
      completion: (textOrNull(value.completion) as Completion | null) ?? null,
      payer_country: textOrNull(value.payer_country),
      dispute: disputeOf(value.dispute),
      raw: value.raw ?? null,
    };
  } catch (error) {
    if (error instanceof EgypayError && error.code === 'framework') throw error;
    throw errFramework(`stored webhook event: ${error instanceof Error ? error.message : String(error)}`);
  }
}

/** The JSON form of a webhook event. */
export function webhookEventJson(event: WebhookEvent): string {
  return encodeJson({ ...event, method: event.method === null ? null : methodJson(event.method) });
}

/** Decode the receipt's stored event. */
export function receiptEvent(r: WebhookReceipt): WebhookEvent {
  let value: unknown;
  try {
    value = decodeJson(r.event);
  } catch (error) {
    throw errFramework(`stored webhook event: ${error instanceof Error ? error.message : String(error)}`);
  }
  return webhookEventFromJson(value);
}

/** An event key as stored (at most 191 characters). */
export function eventKey(key: string): string {
  const chars = Array.from(key);
  return chars.length > 191 ? chars.slice(0, 191).join('') : key;
}

/** Store a verified event; false when its event key was received before. */
export async function insertReceipt(ctx: Ctx, tenantId: string, provider: string, event: WebhookEvent, format: string): Promise<boolean> {
  const at = now(ctx);
  try {
    const inserted = await dbOf(ctx).insertOrIgnore(Receipts, {
      tenant_id: tenantId,
      provider,
      event_key: eventKey(event.event_key),
      status: 'received',
      reference: event.reference,
      attempts: 0n,
      event: webhookEventJson(event),
      format,
      created_at: at,
      updated_at: at,
    });
    return inserted > 0;
  } catch (error) {
    throw wrap(error);
  }
}

async function firstReceipt(q: Knex.QueryBuilder): Promise<WebhookReceipt | null> {
  try {
    const row = await q.first();
    return row ? receiptOf(row) : null;
  } catch (error) {
    throw wrap(error);
  }
}

/** The receipt of an event key. */
export function findReceipt(ctx: Ctx, tenantId: string, provider: string, key: string): Promise<WebhookReceipt | null> {
  return firstReceipt(dbOf(ctx).table(Receipts).where('tenant_id', tenantId).where('provider', provider).where('event_key', eventKey(key)));
}

/** The receipt with id. */
export function findReceiptId(ctx: Ctx, id: bigint): Promise<WebhookReceipt | null> {
  return firstReceipt(dbOf(ctx).table(Receipts).where('id', idParam(id)));
}

/**
 * Receipts to process again: failed or never processed, or stuck in processing, last touched
 * before before, with fewer than maxAttempts attempts.
 */
export async function retryableReceipts(
  ctx: Ctx,
  tenantId: string,
  before: Date,
  limit: number,
  maxAttempts: number,
): Promise<WebhookReceipt[]> {
  const at = timestampText(before);
  try {
    const rows = (await dbOf(ctx)
      .table(Receipts)
      .where('tenant_id', tenantId)
      .where((q) => q.whereIn('status', ['failed', 'received']).orWhere((q2) => q2.where('status', 'processing').where('claimed_at', '<', at)))
      .where('updated_at', '<', at)
      .where('attempts', '<', maxAttempts)
      .orderBy('id')
      .limit(limit)) as Record<string, unknown>[];
    return rows.map(receiptOf);
  } catch (error) {
    throw wrap(error);
  }
}

/** Claim a receipt for processing; false when another worker holds it. */
export async function claimReceipt(ctx: Ctx, id: bigint, staleSeconds: number): Promise<boolean> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const stale = timestampText(new Date(at.getTime() - staleSeconds * 1000));
  try {
    const n = await db.update(
      db
        .table(Receipts)
        .where('id', idParam(id))
        .where((q) => q.whereIn('status', ['received', 'failed']).orWhere((q2) => q2.where('status', 'processing').where('claimed_at', '<', stale))),
      { status: 'processing', claimed_at: at, updated_at: at },
    );
    return n === 1;
  } catch (error) {
    throw wrap(error);
  }
}

/** Record how processing a receipt ended, and count the attempt. */
export async function markReceipt(ctx: Ctx, id: bigint, status: string, reference: string | null, lastError: string | null): Promise<void> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const values: Values = { status, last_error: lastError, updated_at: at };
  if (reference !== null) values.reference = reference;
  if (status === 'processed' || status === 'ignored') values.processed_at = at;
  try {
    await db.update(db.table(Receipts).where('id', idParam(id)), values);
    await db.table(Receipts).where('id', idParam(id)).increment('attempts', 1);
  } catch (error) {
    throw wrap(error);
  }
}

// ---------------------------------------------------------------------------------------------
// Outbox

/** An event waiting to be delivered after its transaction committed (a payment_outbox row). */
export interface OutboxEntry {
  id: bigint;
  tenantId: string;
  paymentTransactionId: bigint;
  kind: string;
  dedupeKey: string;
  payload: string;
  status: string;
  attempts: bigint;
  lastError: string | null;
  claimedAt: Date | null;
  deliveredAt: Date | null;
  createdAt: Date | null;
  updatedAt: Date | null;
}

function outboxOf(row: Record<string, unknown>): OutboxEntry {
  const payload = row.payload;
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    paymentTransactionId: toBigInt(row.payment_transaction_id),
    kind: toText(row.kind) ?? '',
    dedupeKey: toText(row.dedupe_key) ?? '',
    payload: payload === null || payload === undefined ? '' : typeof payload === 'string' ? payload : encodeJson(payload),
    status: toText(row.status) ?? '',
    attempts: toBigInt(row.attempts),
    lastError: toText(row.last_error),
    claimedAt: toDate(row.claimed_at),
    deliveredAt: toDate(row.delivered_at),
    createdAt: toDate(row.created_at),
    updatedAt: toDate(row.updated_at),
  };
}

/** The entry's payload decoded (an empty object when it isn't one). */
export function outboxPayload(e: OutboxEntry): Record<string, unknown> {
  const value = decodeStored(e.payload);
  return isObject(value) ? (value as Record<string, unknown>) : {};
}

/** Queue an event; null when the dedupe key was queued before. */
export async function insertOutbox(
  ctx: Ctx,
  tenantId: string,
  paymentId: bigint,
  kind: string,
  dedupeKey: string,
  payload: unknown,
): Promise<bigint | null> {
  const db = dbOf(ctx);
  const at = now(ctx);
  try {
    const inserted = await db.insertOrIgnore(Outbox, {
      tenant_id: tenantId,
      payment_transaction_id: paymentId,
      kind,
      dedupe_key: dedupeKey,
      payload: encodeJson(payload),
      status: 'pending',
      attempts: 0n,
      created_at: at,
      updated_at: at,
    });
    if (inserted === 0) return null;
    const row = await db.table(Outbox).where('tenant_id', tenantId).where('dedupe_key', dedupeKey).first('id');
    return toBigInt(row?.id);
  } catch (error) {
    throw wrap(error);
  }
}

async function firstOutbox(ctx: Ctx, id: bigint): Promise<OutboxEntry | null> {
  try {
    const row = await dbOf(ctx).table(Outbox).where('id', idParam(id)).first();
    return row ? outboxOf(row) : null;
  } catch (error) {
    throw wrap(error);
  }
}

/** Claim an entry for delivery; null when another worker holds it or it is done. */
export async function claimOutbox(ctx: Ctx, id: bigint, staleSeconds: number): Promise<OutboxEntry | null> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const stale = timestampText(new Date(at.getTime() - staleSeconds * 1000));
  let n: number;
  try {
    n = await db.update(
      db
        .table(Outbox)
        .where('id', idParam(id))
        .where((q) => q.where('status', 'pending').orWhere((q2) => q2.where('status', 'delivering').where('claimed_at', '<', stale))),
      { status: 'delivering', claimed_at: at, updated_at: at },
    );
  } catch (error) {
    throw wrap(error);
  }
  if (n !== 1) return null;
  return firstOutbox(ctx, id);
}

/** Record a delivery: delivered, or back to pending with the error (failed after maxAttempts). */
export async function finishOutbox(ctx: Ctx, id: bigint, deliveryError: string | null, maxAttempts: number): Promise<void> {
  const db = dbOf(ctx);
  const at = now(ctx);
  const row = await firstOutbox(ctx, id);
  const attempts = row === null ? 1n : row.attempts + 1n;
  let values: Values;
  if (deliveryError === null) {
    values = { status: 'delivered', delivered_at: at, last_error: null };
  } else {
    values = { status: attempts >= BigInt(maxAttempts) ? 'failed' : 'pending', last_error: deliveryError };
  }
  values.attempts = attempts;
  values.updated_at = at;
  try {
    await db.update(db.table(Outbox).where('id', idParam(id)), values);
  } catch (error) {
    throw wrap(error);
  }
}

/** Undelivered entries last touched before before, oldest first. */
export async function pendingOutbox(ctx: Ctx, tenantId: string | null, before: Date, limit: number): Promise<OutboxEntry[]> {
  let q = dbOf(ctx).table(Outbox).whereIn('status', ['pending', 'delivering']).where('updated_at', '<', timestampText(before));
  if (tenantId !== null) q = q.where('tenant_id', tenantId);
  try {
    const rows = (await q.orderBy('id').limit(limit)) as Record<string, unknown>[];
    return rows.map(outboxOf);
  } catch (error) {
    throw wrap(error);
  }
}

/** A payment's outbox entries, oldest first. */
export async function outboxFor(ctx: Ctx, paymentId: bigint): Promise<OutboxEntry[]> {
  try {
    const rows = (await dbOf(ctx).table(Outbox).where('payment_transaction_id', idParam(paymentId)).orderBy('id')) as Record<string, unknown>[];
    return rows.map(outboxOf);
  } catch (error) {
    throw wrap(error);
  }
}

// ---------------------------------------------------------------------------------------------
// Mirrors

/** Owner tenantId's mirror of a centrally collected payment. */
export function findMirror(ctx: Ctx, tenantId: string, reference: string): Promise<PaymentTransaction | null> {
  return first(dbOf(ctx).table(Transactions).where('tenant_id', tenantId).where('reference', reference).where('collector', 'central'));
}

/** Store owner tenantId's mirror of a central payment (once). */
export async function insertMirror(ctx: Ctx, tenantId: string, central: PaymentTransaction): Promise<void> {
  const at = now(ctx);
  try {
    await dbOf(ctx).insertOrIgnore(Transactions, {
      tenant_id: tenantId,
      provider: central.provider,
      driver: central.driver,
      reference: central.reference,
      provider_reference: central.providerReference,
      transaction_id: central.transactionId,
      amount_minor: central.amount.minor,
      refunded_minor: 0n,
      currency: central.amount.currency,
      status: 'pending',
      method: central.method ? jsonText(methodJson(central.method)) : null,
      description: central.description,
      action: central.action ? jsonText(central.action) : null,
      customer: jsonText(central.customer),
      metadata: jsonText(central.metadata),
      collector: 'central',
      beneficiary_id: '',
      mirror_of: central.reference,
      needs_review: false,
      created_at: at,
      updated_at: at,
    });
  } catch (error) {
    throw wrap(error);
  }
}
