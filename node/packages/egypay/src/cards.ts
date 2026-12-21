/**
 * Saved cards: a checkout with the `save_card` option asks the gateway to keep the card; when the
 * payment settles with a verified card token (signed webhook or inquiry), egypay stores it
 * (payment_saved_cards, token encrypted with the application key, one row per token) for the
 * customer (the request's customer id). Later charges go through Payments.chargeSavedCard, on
 * the gateway that saved the card, with the same checks and events as any payment.
 */
import { createHash } from 'node:crypto';
import type { CheckoutRequest } from './gateway/checkout.js';
import { type Ctx, background } from './gateway/ctx.js';
import { errConfig, errInvalidRequest, errNotFound } from './gateway/errors.js';
import { type CardToken, type WebhookEvent, newCardToken, supports } from './gateway/gateway.js';
import type { Owner } from './gateway/scope.js';
import { toBigInt, toBool, toDate, toNumber, toText } from './db/database.js';
import type { Driver } from './manager.js';
import type { Applied, Payments, StartedPayment, Update } from './payments.js';
import type { PayoutGateway } from './payouts.js';
import { builtInPayouts } from './payouts.js';
import type { Crypt } from './settings/crypt.js';
import * as store from './store/store.js';
import type { PaymentTransaction } from './store/store.js';

/** The table of the providers' customer ids kept for your customers. */
export const ProviderCustomers = 'payment_provider_customers';

/** The manager's application encrypter and payout drivers. */
export interface ExtrasState {
  crypt: Crypt | null;
  payouts: Map<string, PayoutGateway>;
}

/** @internal A fresh extras state with the built-in payout drivers. */
export function newExtras(): ExtrasState {
  const payouts = new Map<string, PayoutGateway>();
  for (const g of builtInPayouts()) payouts.set(g.name(), g);
  return { crypt: null, payouts };
}

/** A card saved for a customer (a payment_saved_cards row). The token is never serialized. */
export class SavedCard {
  constructor(
    readonly id: bigint,
    /** The owner ('' for central). */
    readonly tenantId: string,
    /** The gateway that saved it (only it can charge it). */
    readonly provider: string,
    /** The customer id given at checkout. */
    readonly customer: string,
    /** The payment that saved it. */
    readonly reference: string,
    /** active or deleted. */
    readonly status: string,
    /** The token, encrypted (not serialized). */
    readonly token: string | null,
    readonly tokenHash: string | null,
    readonly lastFour: string | null,
    readonly brand: string | null,
    readonly expiryMonth: number | null,
    readonly expiryYear: number | null,
    readonly isDefault: boolean,
    readonly createdAt: Date | null,
    readonly updatedAt: Date | null,
    /** The provider's customer the instrument belongs to (needed to charge it at Stripe). */
    readonly providerCustomer: string | null,
    /** card, or another saved instrument kind (paypal). */
    readonly kind: string,
  ) {}

  /** The card as JSON (no token). */
  toJSON(): Record<string, unknown> {
    return {
      id: Number(this.id),
      tenant_id: this.tenantId,
      provider: this.provider,
      customer: this.customer,
      reference: this.reference,
      status: this.status,
      last_four: this.lastFour,
      brand: this.brand,
      expiry_month: this.expiryMonth,
      expiry_year: this.expiryYear,
      is_default: this.isDefault,
      created_at: this.createdAt === null ? null : store.rfc3339Nano(this.createdAt),
      updated_at: this.updatedAt === null ? null : store.rfc3339Nano(this.updatedAt),
      provider_customer: this.providerCustomer,
      kind: this.kind,
    };
  }
}

function savedCardOf(row: Record<string, unknown>): SavedCard {
  const n = (v: unknown) => (v === null || v === undefined ? null : toNumber(v));
  return new SavedCard(
    toBigInt(row.id),
    toText(row.tenant_id) ?? '',
    toText(row.provider) ?? '',
    toText(row.customer) ?? '',
    toText(row.reference) ?? '',
    toText(row.status) ?? '',
    toText(row.token),
    toText(row.token_hash),
    toText(row.last_four),
    toText(row.brand),
    n(row.expiry_month),
    n(row.expiry_year),
    toBool(row.is_default),
    toDate(row.created_at),
    toDate(row.updated_at),
    toText(row.provider_customer),
    toText(row.kind) ?? 'card',
  );
}

/** The customer id a payment was made for ('' when none). */
export function customerIdOf(payment: PaymentTransaction): string {
  const customer = payment.customer;
  if (customer !== null && typeof customer === 'object' && !Array.isArray(customer)) {
    const id = (customer as Record<string, unknown>).id;
    if (typeof id === 'string') return id;
  }
  return '';
}

function tokenHash(token: string): string {
  return createHash('sha256').update(token).digest('hex');
}

const wrapped = async <T>(fn: () => Promise<T>): Promise<T> => {
  try {
    return await fn();
  } catch (error) {
    throw store.wrapError(error);
  }
};

/**
 * Store the card a paid payment saved (inside the settlement transaction, under the payment's
 * row lock). Only payments that asked to save the card and name a customer keep it; the same
 * token is stored once.
 */
async function rememberCard(p: Payments, ctx: Ctx, payment: PaymentTransaction, card: CardToken): Promise<void> {
  const asked = payment.metadata?.egypay_save_card === true;
  const customer = customerIdOf(payment);
  if (!asked || customer === '' || card.token === '') return;
  const hash = tokenHash(card.token);
  const db = store.dbOf(ctx);
  const known = await wrapped(() =>
    db.table(store.SavedCards).where('tenant_id', payment.tenantId).where('provider', payment.provider).where('token_hash', hash).first('id'),
  );
  if (known) return;
  const crypt = p.egypay().encrypter();
  let token: string;
  try {
    token = crypt.encryptString(card.token);
  } catch (error) {
    throw errConfig(`cannot encrypt a card token: ${error instanceof Error ? error.message : String(error)}`);
  }
  const at = store.now(ctx);
  await wrapped(() =>
    db.insertOrIgnore(store.SavedCards, {
      tenant_id: payment.tenantId,
      provider: payment.provider,
      customer,
      reference: payment.reference,
      status: 'active',
      token,
      token_hash: hash,
      last_four: card.last_four,
      brand: card.brand,
      expiry_month: card.expiry_month === null ? null : BigInt(card.expiry_month),
      expiry_year: card.expiry_year === null ? null : BigInt(card.expiry_year),
      is_default: false,
      provider_customer: card.provider_customer,
      kind: card.kind === '' ? 'card' : card.kind,
      created_at: at,
      updated_at: at,
    }),
  );
  if (card.provider_customer !== null) await rememberProviderCustomer(ctx, payment, card.provider_customer);
}

/** Keep the provider's customer id for one of your customers (the first one wins). */
async function rememberProviderCustomer(ctx: Ctx, payment: PaymentTransaction, providerCustomer: string): Promise<void> {
  const customer = customerIdOf(payment);
  if (customer === '') return;
  const at = store.now(ctx);
  await wrapped(() =>
    store.dbOf(ctx).insertOrIgnore(ProviderCustomers, {
      tenant_id: payment.tenantId,
      provider: payment.provider,
      customer,
      provider_customer_id: providerCustomer,
      created_at: at,
      updated_at: at,
    }),
  );
}

/** The provider's customer id kept for customer ('' when none). */
export async function knownProviderCustomer(ctx: Ctx, tenantId: string, provider: string, customer: string): Promise<string> {
  const row = await wrapped(() =>
    store.dbOf(ctx).table(ProviderCustomers).where('tenant_id', tenantId).where('provider', provider).where('customer', customer).first('provider_customer_id'),
  );
  return row ? (toText(row.provider_customer_id) ?? '') : '';
}

/**
 * Give a provider that keeps customers (Stripe) the one it made for the request's customer,
 * unless the request names one.
 */
export async function withProviderCustomer(ctx: Ctx, tenantId: string, provider: string, request: CheckoutRequest): Promise<void> {
  const id = request.customer.id;
  if (id === null || id === '') return;
  if (Object.prototype.hasOwnProperty.call(request.options, 'provider_customer')) return;
  const known = await knownProviderCustomer(ctx, tenantId, provider, id);
  if (known === '') return;
  request.options = { ...request.options, provider_customer: known };
}

/** Whether payment already saved a card. */
async function savedBy(ctx: Ctx, payment: PaymentTransaction): Promise<boolean> {
  const row = await wrapped(() =>
    store.dbOf(ctx).table(store.SavedCards).where('tenant_id', payment.tenantId).where('provider', payment.provider).where('reference', payment.reference).first('id'),
  );
  return row !== undefined && row !== null;
}

/**
 * Store the card an update reports for a paid payment (on the transition, or by a later inquiry
 * that looked it up): kept once per token. It runs in the settlement transaction.
 */
export async function keepCard(p: Payments, ctx: Ctx, u: Update, result: Applied): Promise<void> {
  if (u.card === null || result.mismatch || result.payment === null || u.status !== 'paid' || result.payment.status !== 'paid') return;
  await rememberCard(p, ctx, result.payment, u.card);
}

/**
 * The best-effort card lookup after a signed paid webhook that carried no card, for a payment
 * that asked to save one: the driver's inquiry is where it finds the card. A failed lookup is
 * logged (the next webhook or a sync tries again).
 */
export async function lookUpCard(p: Payments, ctx: Ctx, owner: Owner, event: WebhookEvent, driver: Driver, result: Applied): Promise<void> {
  const payment = result.payment;
  if (
    event.kind !== 'payment' ||
    event.card !== null ||
    event.status !== 'paid' ||
    result.mismatch ||
    payment === null ||
    payment.status !== 'paid' ||
    store.paymentRef(payment).save_card_for === null ||
    !supports(driver.capabilities(), 'inquire')
  ) {
    return;
  }
  try {
    if (await savedBy(p.in(ctx, owner), payment)) return;
  } catch {
    return;
  }
  try {
    await p.syncPayment(ctx, payment);
  } catch (error) {
    p.egypay().log().warn('egypay saved card lookup failed', {
      reference: payment.reference,
      error: error instanceof Error ? error.message : String(error),
    });
  }
}

/** The active cards saved for customer in p's scope, newest first. */
export async function savedCards(p: Payments, customer: string, ctx: Ctx = background): Promise<SavedCard[]> {
  const owner = p.owner(ctx);
  const sctx = p.in(ctx, owner);
  const rows = await wrapped(() =>
    store.dbOf(sctx).table(store.SavedCards).where('tenant_id', owner).where('customer', customer).where('status', 'active').orderBy('id', 'desc'),
  );
  return (rows as Record<string, unknown>[]).map(savedCardOf);
}

async function savedCard(p: Payments, ctx: Ctx, owner: Owner, id: bigint): Promise<SavedCard> {
  const sctx = p.in(ctx, owner);
  const row = await wrapped(() =>
    store.dbOf(sctx).table(store.SavedCards).where('tenant_id', owner).where('id', store.idParam(id)).where('status', 'active').first(),
  );
  if (!row) throw errNotFound(`saved card #${id}`);
  return savedCardOf(row as Record<string, unknown>);
}

/** Forget a saved card (the token is erased). */
export async function deleteSavedCard(p: Payments, id: bigint, ctx: Ctx = background): Promise<void> {
  const owner = p.owner(ctx);
  const card = await savedCard(p, ctx, owner, id);
  const sctx = p.in(ctx, owner);
  const db = store.dbOf(sctx);
  await wrapped(() => db.update(db.table(store.SavedCards).where('id', store.idParam(card.id)), { status: 'deleted', token: null, updated_at: store.now(sctx) }));
}

/**
 * Charge saved card cardId; the request's customer id must be the card's customer. It runs on
 * the gateway that saved the card and is stored like any checkout.
 */
export async function chargeSavedCard(p: Payments, cardId: bigint, request: CheckoutRequest, ctx: Ctx = background): Promise<StartedPayment> {
  const owner = p.owner(ctx);
  const card = await savedCard(p, ctx, owner, cardId);
  if (request.customer.id === null || request.customer.id !== card.customer) {
    throw errInvalidRequest('the card belongs to another customer');
  }
  const crypt = p.egypay().encrypter();
  let token: string;
  try {
    token = crypt.decryptString(card.token ?? '');
  } catch (error) {
    throw errConfig(`cannot decrypt a card token: ${error instanceof Error ? error.message : String(error)}`);
  }
  const instrument = newCardToken(token, {
    kind: card.kind,
    provider_customer: card.providerCustomer,
    last_four: card.lastFour,
    brand: card.brand,
  });
  return p.start(ctx, owner, card.provider, request, instrument);
}
