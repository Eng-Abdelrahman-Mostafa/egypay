import { randomBytes } from 'node:crypto';
import { errInvalidRequest } from './errors.js';
import { isObject, type JsonObject } from './json.js';
import { type Method, methodJson, parseMethod } from './method.js';
import { type Money, moneyDecimal, moneyFromJson, moneyString } from './money.js';
import type { Status } from './status.js';

export type Language = 'ar' | 'en';

/** The payer. */
export interface Customer {
  id: string | null;
  first_name: string;
  last_name: string;
  email: string;
  phone: string;
  city: string | null;
  street: string | null;
  country: string | null;
}

export function emptyCustomer(): Customer {
  return { id: null, first_name: '', last_name: '', email: '', phone: '', city: null, street: null, country: null };
}

export function customerFullName(c: Customer): string {
  return `${c.first_name} ${c.last_name}`.trim();
}

const orNA = (v: string) => (v.trim() === '' ? 'NA' : v);
export const firstNameOrNA = (c: Customer) => orNA(c.first_name);
export const lastNameOrNA = (c: Customer) => orNA(c.last_name);

/** A line item. */
export interface Item {
  id: string;
  name: string;
  description: string | null;
  unit_price: Money;
  quantity: number;
}

export function itemTotalMinor(i: Item): bigint {
  return i.unit_price.minor * BigInt(i.quantity);
}

/** A checkout request. */
export interface CheckoutRequest {
  reference: string;
  amount: Money;
  description: string | null;
  customer: Customer;
  items: Item[];
  methods: Method[];
  return_url: string | null;
  webhook_url: string | null;
  language: Language;
  /** Seconds until the payment expires. */
  expires_in: number | null;
  metadata: JsonObject;
  options: JsonObject;
  idempotency_key: string | null;
  on_behalf_of: string | null;
}

/** A checkout request for an amount, with a fresh `pay_` reference. */
export function newCheckoutRequest(amount: Money, fields: Partial<CheckoutRequest> = {}): CheckoutRequest {
  return {
    reference: newReference(),
    amount,
    description: null,
    customer: emptyCustomer(),
    items: [],
    methods: [],
    return_url: null,
    webhook_url: null,
    language: 'ar',
    expires_in: null,
    metadata: {},
    options: {},
    idempotency_key: null,
    on_behalf_of: null,
    ...fields,
  };
}

const str = (v: unknown): string | null => (typeof v === 'string' ? v : null);

/** Parse a checkout request's JSON form (the vectors' and the HTTP API's). */
export function parseCheckoutRequest(value: unknown): CheckoutRequest {
  if (!isObject(value)) throw new Error('a checkout request must be an object');
  const language = (value.language ?? 'ar') as string;
  if (language !== 'ar' && language !== 'en') throw new Error(`unknown language "${language}"`);
  const c = isObject(value.customer) ? value.customer : {};
  const customer: Customer = {
    id: str(c.id),
    first_name: str(c.first_name) ?? '',
    last_name: str(c.last_name) ?? '',
    email: str(c.email) ?? '',
    phone: str(c.phone) ?? '',
    city: str(c.city),
    street: str(c.street),
    country: str(c.country),
  };
  const items = Array.isArray(value.items)
    ? value.items.map((raw): Item => {
        const i = isObject(raw) ? raw : {};
        return {
          id: str(i.id) ?? '',
          name: str(i.name) ?? '',
          description: str(i.description),
          unit_price: moneyFromJson(i.unit_price),
          quantity: Number(String(i.quantity ?? 0)),
        };
      })
    : [];
  const methods = Array.isArray(value.methods) ? value.methods.map(parseMethod) : [];
  const expires = value.expires_in;
  return {
    reference: str(value.reference) ?? newReference(),
    amount: moneyFromJson(value.amount),
    description: str(value.description),
    customer,
    items,
    methods,
    return_url: str(value.return_url),
    webhook_url: str(value.webhook_url),
    language,
    expires_in: expires === null || expires === undefined ? null : Number(String(expires)),
    metadata: isObject(value.metadata) ? value.metadata : {},
    options: isObject(value.options) ? value.options : {},
    idempotency_key: str(value.idempotency_key),
    on_behalf_of: str(value.on_behalf_of),
  };
}

/** The JSON form of a checkout request. */
export function checkoutRequestJson(r: CheckoutRequest): Record<string, unknown> {
  return {
    ...r,
    methods: r.methods.map(methodJson),
  };
}

/** A string option, when set and not blank. */
export function optionString(r: CheckoutRequest, key: string): string | undefined {
  const v = r.options[key];
  return typeof v === 'string' && v.trim() !== '' ? v : undefined;
}

/** A boolean option. */
export function optionBool(r: CheckoutRequest, key: string): boolean {
  return r.options[key] === true;
}

export function primaryMethod(r: CheckoutRequest): Method | undefined {
  return r.methods[0];
}

export function descriptionOr(r: CheckoutRequest, fallback: string): string {
  return r.description ?? fallback;
}

/** The items, or one item for the whole amount. */
export function itemsOrTotal(r: CheckoutRequest): Item[] {
  if (r.items.length > 0) return r.items;
  return [
    {
      id: r.reference,
      name: descriptionOr(r, 'Payment ' + r.reference),
      description: null,
      unit_price: r.amount,
      quantity: 1,
    },
  ];
}

/** Byte length of a string in UTF-8. */
export function byteLength(s: string): number {
  return Buffer.byteLength(s, 'utf8');
}

/** Validate a checkout request: positive amount, 1–64 byte reference, items adding up. */
export function validateCheckoutRequest(r: CheckoutRequest): void {
  if (r.amount.minor <= 0n) throw errInvalidRequest(`the amount must be positive, got ${moneyString(r.amount)}`);
  if (r.reference.trim() === '' || byteLength(r.reference) > 64) {
    throw errInvalidRequest('the reference must be 1 to 64 characters');
  }
  if (r.items.length > 0) {
    let total = 0n;
    for (const item of r.items) {
      if (item.unit_price.currency !== r.amount.currency) {
        throw errInvalidRequest("every item must be in the payment's currency");
      }
      total += itemTotalMinor(item);
    }
    if (total !== r.amount.minor) {
      throw errInvalidRequest(`the items add up to ${total} minor units, the amount is ${r.amount.minor}`);
    }
  }
}

const referenceAlphabet = 'abcdefghijklmnopqrstuvwxyz234567';

/** n random characters of the lower-case base32 alphabet. */
export function randomToken(n: number): string {
  const bytes = randomBytes(n);
  let out = '';
  for (const b of bytes) out += referenceAlphabet[b % referenceAlphabet.length];
  return out;
}

/** A fresh payment reference: `pay_` + 24 random characters. */
export function newReference(): string {
  return 'pay_' + randomToken(24);
}

export const ActionType = {
  Redirect: 'redirect',
  Iframe: 'iframe',
  HostedSession: 'hosted_session',
  Lightbox: 'lightbox',
  ReferenceCode: 'reference_code',
  AwaitApproval: 'await_approval',
} as const;

/** What the frontend does next. */
export type Action =
  | { type: 'redirect'; url: string }
  | { type: 'iframe'; url: string }
  | { type: 'hosted_session'; session_id: string; url: string; script_url: string | null; public_key: string | null }
  | { type: 'lightbox'; script_url: string; params: JsonObject }
  | { type: 'reference_code'; code: string; network: string; expires_at: string | null; qr_code: string | null }
  | { type: 'await_approval'; channel: string; qr_code: string | null };

export const redirect = (url: string): Action => ({ type: 'redirect', url });
export const iframe = (url: string): Action => ({ type: 'iframe', url });
export const hostedSession = (
  sessionId: string,
  url: string,
  scriptUrl: string | null,
  publicKey: string | null,
): Action => ({ type: 'hosted_session', session_id: sessionId, url, script_url: scriptUrl, public_key: publicKey });
export const lightbox = (scriptUrl: string, params: JsonObject): Action => ({
  type: 'lightbox',
  script_url: scriptUrl,
  params,
});
export const referenceCode = (
  code: string,
  network: string,
  expiresAt: string | null,
  qrCode: string | null,
): Action => ({ type: 'reference_code', code, network, expires_at: expiresAt, qr_code: qrCode });
export const awaitApproval = (channel: string, qrCode: string | null): Action => ({
  type: 'await_approval',
  channel,
  qr_code: qrCode,
});

/** The URL the payer goes to, for redirect, iframe and hosted session actions. */
export function actionLink(a: Action): string | undefined {
  switch (a.type) {
    case 'redirect':
    case 'iframe':
    case 'hosted_session':
      return a.url;
  }
  return undefined;
}

/** Parse an action's JSON form. */
export function parseAction(value: unknown): Action {
  if (!isObject(value)) throw new Error('an action must be an object');
  const s = (k: string) => (typeof value[k] === 'string' ? (value[k] as string) : '');
  const n = (k: string) => (typeof value[k] === 'string' ? (value[k] as string) : null);
  switch (value.type) {
    case 'redirect':
      return { type: 'redirect', url: s('url') };
    case 'iframe':
      return { type: 'iframe', url: s('url') };
    case 'hosted_session':
      return { type: 'hosted_session', session_id: s('session_id'), url: s('url'), script_url: n('script_url'), public_key: n('public_key') };
    case 'lightbox':
      return { type: 'lightbox', script_url: s('script_url'), params: isObject(value.params) ? value.params : {} };
    case 'reference_code':
      return { type: 'reference_code', code: s('code'), network: s('network'), expires_at: n('expires_at'), qr_code: n('qr_code') };
    case 'await_approval':
      return { type: 'await_approval', channel: s('channel'), qr_code: n('qr_code') };
  }
  throw new Error(`unknown checkout action "${String(value.type)}"`);
}

/** A started checkout. */
export interface Checkout {
  provider: string;
  reference: string;
  provider_reference: string | null;
  status: Status;
  action: Action;
  amount: Money;
  raw_request: unknown;
  raw_response: unknown;
}

/** An integer as a JSON-safe value: a number, or decimal text beyond 2^53. */
export function jsonSafeInteger(value: bigint): number | string {
  return value <= BigInt(Number.MAX_SAFE_INTEGER) && value >= BigInt(Number.MIN_SAFE_INTEGER) ? Number(value) : value.toString();
}

/** What a frontend needs to continue the checkout: plain JSON (JSON.stringify works on it). */
export function checkoutFrontend(c: Checkout): Record<string, unknown> {
  const link = actionLink(c.action) ?? null;
  return {
    reference: c.reference,
    provider: c.provider,
    status: c.status,
    amount: moneyDecimal(c.amount),
    // A number, so the result goes straight through JSON.stringify (text beyond 2^53).
    amount_minor: jsonSafeInteger(c.amount.minor),
    currency: c.amount.currency,
    link,
    redirect_url: link,
    payment_link: link,
    action: c.action,
  };
}
