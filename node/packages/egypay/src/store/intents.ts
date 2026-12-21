/** Payment intents, their attempts, and the exchange rates locked for them. */
import type { Knex } from 'knex';
import { toBigInt, toBigIntOrNull, toDate, toText, wrap } from '../db/database.js';
import type { Ctx } from '../gateway/ctx.js';
import { errNotFound } from '../gateway/errors.js';
import { isObject } from '../gateway/json.js';
import { type Money, moneyDecimal, parseCurrency } from '../gateway/money.js';
import {
  Intents,
  Refunds,
  Transactions,
  type PaymentTransaction,
  type Values,
  dbOf,
  idParam,
  decodeStored,
  jsonText,
  now,
  paymentOf,
} from './store.js';

/** The table of exchange rates locked for intents. */
export const Quotes = 'payment_fx_quotes';

/** The table of routing rules, one row per rule. */
export const RoutingRules = 'payment_routing_rules';

/**
 * What is to be paid, before a gateway is chosen (a payment_intents row). Every gateway attempt
 * is a payment transaction with this intent's id.
 */
export interface PaymentIntent {
  id: bigint;
  tenantId: string;
  /** The intent's reference (pi_…, unguessable). */
  reference: string;
  idempotencyKey: string | null;
  amount: Money;
  /** open, paid or cancelled. */
  status: string;
  description: string | null;
  customer: unknown;
  items: unknown;
  metadata: Record<string, unknown>;
  /** The tenant a central intent collects for ('' otherwise). */
  beneficiaryId: string;
  paidTransactionId: bigint | null;
  paidAt: Date | null;
  createdAt: Date | null;
  updatedAt: Date | null;
  /** The hash of the routing rules its decision was taken with (null: no rules). */
  rulesHash: string | null;
  /** The resolved customer country. */
  country: string | null;
  /** The checkout request every attempt starts from (JSON). */
  template: string;
  /** The stored routing plan (JSON), null until rules decided it. */
  routingDecision: string | null;
  /** The redacted routing context (JSON). */
  context: string | null;
  fingerprint: string | null;
}

/** Whether more attempts may start (not paid, not cancelled). */
export function intentIsOpen(i: PaymentIntent): boolean {
  return i.status === 'open';
}

/** The JSON a frontend reads. */
export function intentFrontend(i: PaymentIntent): Record<string, unknown> {
  return {
    reference: i.reference,
    status: i.status,
    amount: moneyDecimal(i.amount),
    amount_minor: i.amount.minor,
    currency: i.amount.currency,
  };
}

const storedText = (value: unknown): string | null => {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string') return value;
  if (Buffer.isBuffer(value)) return value.toString('utf8');
  return JSON.stringify(value);
};

function intentOf(row: Record<string, unknown>): PaymentIntent {
  const currency = parseCurrency(String(row.currency ?? ''));
  const metadata = decodeStored(row.metadata);
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    reference: toText(row.reference) ?? '',
    idempotencyKey: toText(row.idempotency_key),
    amount: { minor: toBigInt(row.amount_minor), currency },
    status: toText(row.status) ?? '',
    description: toText(row.description),
    customer: decodeStored(row.customer),
    items: decodeStored(row.items),
    metadata: isObject(metadata) ? (metadata as Record<string, unknown>) : {},
    beneficiaryId: toText(row.beneficiary_id) ?? '',
    paidTransactionId: toBigIntOrNull(row.paid_transaction_id),
    paidAt: toDate(row.paid_at),
    createdAt: toDate(row.created_at),
    updatedAt: toDate(row.updated_at),
    rulesHash: toText(row.rules_hash),
    country: toText(row.country),
    template: storedText(row.options) ?? '',
    routingDecision: storedText(row.routing_decision),
    context: storedText(row.context),
    fingerprint: toText(row.fingerprint),
  };
}

/** A new intent row. */
export interface NewIntent {
  tenantId: string;
  reference: string;
  idempotencyKey?: string | null;
  fingerprint: string;
  amount: Money;
  description?: string | null;
  customer?: unknown;
  items?: unknown;
  metadata?: Record<string, unknown> | null;
  template?: unknown;
  beneficiaryId: string;
}

/** Insert an open intent; null when the reference or idempotency key is taken. */
export async function insertIntent(ctx: Ctx, n: NewIntent): Promise<PaymentIntent | null> {
  const at = now(ctx);
  let inserted: number;
  try {
    inserted = await dbOf(ctx).insertOrIgnore(Intents, {
      tenant_id: n.tenantId,
      reference: n.reference,
      idempotency_key: n.idempotencyKey ?? null,
      fingerprint: n.fingerprint,
      amount_minor: n.amount.minor,
      currency: n.amount.currency,
      status: 'open',
      description: n.description ?? null,
      customer: jsonText(n.customer),
      items: jsonText(n.items),
      metadata: jsonText(n.metadata ?? {}),
      options: jsonText(n.template),
      beneficiary_id: n.beneficiaryId,
      created_at: at,
      updated_at: at,
    });
  } catch (error) {
    throw wrap(error);
  }
  if (inserted === 0) return null;
  return findIntent(ctx, n.tenantId, n.reference);
}

async function firstIntent(q: Knex.QueryBuilder): Promise<PaymentIntent | null> {
  let row: Record<string, unknown> | undefined;
  try {
    row = await q.first();
  } catch (error) {
    throw wrap(error);
  }
  return row ? intentOf(row) : null;
}

/** The intent of owner tenantId with reference (null when there is none). */
export function findIntent(ctx: Ctx, tenantId: string, reference: string): Promise<PaymentIntent | null> {
  return firstIntent(dbOf(ctx).table(Intents).where('tenant_id', tenantId).where('reference', reference));
}

/** The intent with id (null when there is none). */
export function findIntentId(ctx: Ctx, id: bigint): Promise<PaymentIntent | null> {
  return firstIntent(dbOf(ctx).table(Intents).where('id', idParam(id)));
}

/** The intent of owner tenantId with an idempotency key. */
export function findIntentByKey(ctx: Ctx, tenantId: string, key: string): Promise<PaymentIntent | null> {
  return firstIntent(dbOf(ctx).table(Intents).where('tenant_id', tenantId).where('idempotency_key', key));
}

/** Read the intent with id under a row lock (call it inside a transaction). */
export async function lockIntent(ctx: Ctx, id: bigint): Promise<PaymentIntent> {
  const db = dbOf(ctx);
  const intent = await firstIntent(db.lockForUpdate(db.table(Intents).where('id', idParam(id))));
  if (intent === null) throw errNotFound(`payment intent #${id}`);
  return intent;
}

/**
 * Record transactionId as the attempt that paid intent id, unless another attempt already did
 * (a conditional update, so concurrent attempts can't both win); whether this one won.
 */
export async function claimIntentPaid(ctx: Ctx, id: bigint, transactionId: bigint): Promise<boolean> {
  const db = dbOf(ctx);
  const at = now(ctx);
  try {
    const n = await db.update(db.table(Intents).where('id', idParam(id)).whereNull('paid_transaction_id'), {
      status: 'paid',
      paid_transaction_id: transactionId,
      paid_at: at,
      updated_at: at,
    });
    return n > 0;
  } catch (error) {
    throw wrap(error);
  }
}

/** Update the intent (and its updated_at). */
export async function updateIntent(ctx: Ctx, id: bigint, values: Values = {}): Promise<void> {
  const db = dbOf(ctx);
  try {
    await db.update(db.table(Intents).where('id', idParam(id)), { ...values, updated_at: now(ctx) });
  } catch (error) {
    throw wrap(error);
  }
}

/**
 * Store a routing plan on intent id unless one is stored already (the first one wins), then
 * read the intent back.
 */
export async function storePlan(
  ctx: Ctx,
  id: bigint,
  plan: string,
  rulesHash: string,
  country: string | null,
  routingContext: string,
): Promise<PaymentIntent | null> {
  const db = dbOf(ctx);
  try {
    await db.update(db.table(Intents).where('id', idParam(id)).whereNull('routing_decision'), {
      routing_decision: plan,
      rules_hash: rulesHash,
      country,
      context: routingContext,
      updated_at: now(ctx),
    });
  } catch (error) {
    throw wrap(error);
  }
  return findIntentId(ctx, id);
}

/** The attempts of intent id, oldest first. */
export async function intentAttempts(ctx: Ctx, intentId: bigint): Promise<PaymentTransaction[]> {
  try {
    const rows = (await dbOf(ctx).table(Transactions).where('intent_id', idParam(intentId)).orderBy('id')) as Record<string, unknown>[];
    return rows.map(paymentOf);
  } catch (error) {
    throw wrap(error);
  }
}

/** An exchange rate locked for an intent (a payment_fx_quotes row). */
export interface Quote {
  id: bigint;
  tenantId: string;
  reference: string;
  intentId: bigint;
  generation: bigint;
  baseMinor: bigint;
  baseCurrency: string;
  presentmentCurrency: string;
  rate: string;
  per: string;
  rateDate: string | null;
  rateProvider: string;
  rounding: string;
  markupBps: bigint;
  expiresAt: Date;
}

function quoteOf(row: Record<string, unknown>): Quote {
  return {
    id: toBigInt(row.id),
    tenantId: toText(row.tenant_id) ?? '',
    reference: toText(row.reference) ?? '',
    intentId: toBigInt(row.intent_id),
    generation: toBigInt(row.generation),
    baseMinor: toBigInt(row.base_minor),
    baseCurrency: toText(row.base_currency) ?? '',
    presentmentCurrency: toText(row.presentment_currency) ?? '',
    rate: toText(row.rate) ?? '',
    per: toText(row.per) ?? '',
    rateDate: toText(row.rate_date),
    rateProvider: toText(row.rate_provider) ?? '',
    rounding: toText(row.rounding) ?? '',
    markupBps: toBigInt(row.markup_bps),
    expiresAt: toDate(row.expires_at) ?? new Date(0),
  };
}

async function firstQuote(q: Knex.QueryBuilder): Promise<Quote | null> {
  try {
    const row = await q.first();
    return row ? quoteOf(row) : null;
  } catch (error) {
    throw wrap(error);
  }
}

/** The newest quote of intent id into currency (null when there is none). */
export function latestQuote(ctx: Ctx, tenantId: string, intentId: bigint, currency: string): Promise<Quote | null> {
  return firstQuote(
    dbOf(ctx)
      .table(Quotes)
      .where('tenant_id', tenantId)
      .where('intent_id', idParam(intentId))
      .where('presentment_currency', currency)
      .orderBy('generation', 'desc'),
  );
}

/**
 * Store a quote unless one of the same generation exists (a concurrent request's quote wins),
 * then read the stored one back.
 */
export async function insertQuote(ctx: Ctx, q: Omit<Quote, 'id'>): Promise<Quote | null> {
  const db = dbOf(ctx);
  const at = now(ctx);
  try {
    await db.insertOrIgnore(Quotes, {
      tenant_id: q.tenantId,
      reference: q.reference,
      intent_id: q.intentId,
      generation: q.generation,
      base_minor: q.baseMinor,
      base_currency: q.baseCurrency,
      presentment_currency: q.presentmentCurrency,
      rate: q.rate,
      per: q.per,
      rate_date: q.rateDate,
      rate_provider: q.rateProvider,
      rounding: q.rounding,
      markup_bps: q.markupBps,
      expires_at: q.expiresAt,
      created_at: at,
      updated_at: at,
    });
  } catch (error) {
    throw wrap(error);
  }
  return firstQuote(
    db
      .table(Quotes)
      .where('tenant_id', q.tenantId)
      .where('intent_id', idParam(q.intentId))
      .where('presentment_currency', q.presentmentCurrency)
      .where('generation', idParam(q.generation)),
  );
}

/** Record the base-currency amount of a refund (once). */
export async function setRefundBase(ctx: Ctx, id: bigint, baseMinor: bigint): Promise<void> {
  const db = dbOf(ctx);
  try {
    await db.update(db.table(Refunds).where('id', idParam(id)).whereNull('base_amount_minor'), { base_amount_minor: baseMinor });
  } catch (error) {
    throw wrap(error);
  }
}
