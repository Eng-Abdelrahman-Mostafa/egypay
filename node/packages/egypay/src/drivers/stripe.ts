/**
 * Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
 * cancellation, saved cards charged off-session, and `Stripe-Signature` webhooks (disputes
 * included).
 *
 * Credentials: `secret_key` (`sk_test_…`/`rk_test_…` in sandbox mode, `sk_live_…`/`rk_live_…` in
 * live mode: a key that contradicts the mode is refused) and `webhook_secret` (the endpoint's
 * `whsec_…`; several, comma-separated, while rolling it). Options: `base_url`, `api_version`,
 * `ui_mode` (`hosted_page` or `embedded_page`), `capture` (`manual`), `adaptive_pricing`
 * (`false` turns it off), `account_country` (`AE` allows the three-decimal currencies),
 * `webhook_tolerance` (seconds, checked in both directions).
 *
 * Webhook endpoints must send snapshot events with an API version of the same release train as
 * {@link apiVersion}; thin events are refused as a configuration error.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  Operation,
  awaitApproval,
  card as cardMethod,
  currencyExponent,
  currencyFacts,
  descriptionOr,
  errConfig,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errInvalidState,
  errMissingSignature,
  errNotConfigured,
  errStaleCallback,
  firstText as jsonFirstText,
  hostedSession,
  isObject,
  itemsOrTotal,
  methodString,
  newCardToken,
  newInquiry,
  newWebhookEvent,
  optionBool,
  otherMethod,
  parseCurrency,
  pointer,
  redactedValue,
  redirect,
  requireProviderReference,
  simpleMethod,
  sortedKeys,
  text as jsonText,
  unixNow,
  type Action,
  type Capabilities,
  type CardToken,
  type Checkout,
  type CheckoutRequest,
  type ConfigKeys,
  type Ctx,
  type Currency,
  type DriverConfig,
  type Gateway,
  type Header,
  type IncomingRequest,
  type Inquiry,
  type Method,
  type Money,
  type OperationResult,
  type OperationStatus,
  type PaymentRef,
  type QueryPair,
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
  type WebhookKind,
} from '../gateway/index.js';
import { hexEq, hmacSha256Hex } from '../signature/index.js';

/** The webhook signature header. */
export const signatureHeader = 'stripe-signature';

/** The API version egypay is written against (sent as `Stripe-Version`). */
export const apiVersion = '2026-12-16.endive';

/** The replay window, in seconds. */
export const defaultTolerance = 300n;

/** The query parameter added to the success URL; Stripe fills in `{CHECKOUT_SESSION_ID}`. */
export const returnSessionParam = 'session_id';

const host = 'https://api.stripe.com';

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);
const U64_MAX = 2n ** 64n - 1n;

// Currencies Stripe charges without decimals (its wire amount is whole units).
const zeroDecimal = ['BIF', 'CLP', 'DJF', 'GNF', 'JPY', 'KMF', 'KRW', 'MGA', 'PYG', 'RWF', 'VND', 'VUV', 'XAF', 'XOF', 'XPF'];

// Sent as two-decimal amounts whose decimals must be `00`.
const twoDecimalWhole = ['ISK', 'UGX'];

// Three-decimal currencies (UAE accounts only).
const threeDecimal = ['BHD', 'JOD', 'KWD', 'OMR', 'TND'];

const base = (config: DriverConfig) => config.baseUrl(host, host);

/** The secret key, refused when its prefix contradicts the configured mode. */
function secretKey(config: DriverConfig): string {
  const key = config.secret('secret_key');
  const live = key.startsWith('sk_live_') || key.startsWith('rk_live_');
  const test = key.startsWith('sk_test_') || key.startsWith('rk_test_');
  const expectedLive = config.mode === 'live';
  if ((expectedLive && test) || (!expectedLive && live)) {
    const kind = expectedLive ? 'live' : 'test';
    throw errNotConfigured(config.name, `a ${kind} secret_key (the key's prefix contradicts the mode)`);
  }
  return key;
}

function headers(config: DriverConfig): Header[] {
  const key = secretKey(config);
  return [
    { name: 'Authorization', value: 'Bearer ' + key },
    { name: 'Stripe-Version', value: config.getOr('api_version', apiVersion) },
  ];
}

function withKey(config: DriverConfig, key: string): Header[] {
  return [...headers(config), { name: 'Idempotency-Key', value: key }];
}

/** The exponent Stripe's wire amounts use for a currency. */
export function wireExponent(currency: string): number {
  const code = currency.toUpperCase();
  if (zeroDecimal.includes(code)) return 0;
  if (threeDecimal.includes(code)) return 3;
  return 2;
}

const pow10 = (n: number): bigint => 10n ** BigInt(n);

/** An amount as Stripe's wire integer; invalid_request when it can't be expressed. */
export function toWire(money: Money): bigint {
  const code = money.currency;
  const iso = currencyExponent(code);
  const wire = wireExponent(code);
  let minor: bigint;
  if (wire >= iso) {
    const factor = pow10(wire - iso);
    minor = money.minor * factor;
    if (minor > I64_MAX || minor < I64_MIN) throw errInvalidRequest('amount too large');
  } else {
    const factor = pow10(iso - wire);
    if (money.minor % factor !== 0n) throw errInvalidRequest(`Stripe takes ${code} in whole units`);
    minor = money.minor / factor;
  }
  if (twoDecimalWhole.includes(code) && minor % 100n !== 0n) {
    throw errInvalidRequest(`Stripe takes ${code} in whole units`);
  }
  return minor;
}

/** A Stripe wire integer as an amount. */
export function fromWire(amount: bigint, currency: Currency): Money {
  const iso = currencyExponent(currency);
  const wire = wireExponent(currency);
  let minor: bigint;
  if (wire >= iso) {
    minor = amount / pow10(wire - iso);
  } else {
    minor = amount * pow10(iso - wire);
    if (minor > I64_MAX) minor = I64_MAX;
    else if (minor < I64_MIN) minor = I64_MIN;
  }
  return { minor, currency };
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const textOr = (value: unknown, path: string): string => jsonText(value, path) ?? '';
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

/** The value at a pointer when it is a JSON integer (i64). */
function integer(value: unknown, path: string): bigint | undefined {
  const v = pointer(value, path).value;
  if (!(v instanceof JsonNumber)) return undefined;
  const n = v.toBigInt();
  if (n === undefined || n > I64_MAX || n < I64_MIN) return undefined;
  return n;
}

/** The value at a pointer when it is a non-negative JSON integer (u64). */
function unsigned(value: unknown, path: string): bigint | undefined {
  const v = pointer(value, path).value;
  if (!(v instanceof JsonNumber)) return undefined;
  if (!/^\d+$/.test(v.text)) return undefined;
  const n = BigInt(v.text);
  return n > U64_MAX ? undefined : n;
}

function field(value: unknown, key: string): { found: boolean; value: unknown } {
  if (!isObject(value) || !Object.prototype.hasOwnProperty.call(value, key)) return { found: false, value: undefined };
  return { found: true, value: value[key] };
}

function tryCurrency(code: string): Currency | undefined {
  try {
    return parseCurrency(code.toUpperCase());
  } catch {
    return undefined;
  }
}

function currencyOf(value: unknown, fallback: Currency): Currency {
  const code = jsonText(value, '/currency');
  if (code !== undefined) {
    const c = tryCurrency(code);
    if (c !== undefined) return c;
  }
  return fallback;
}

function moneyAt(value: unknown, path: string, fallback: Currency): Money | null {
  const amount = integer(value, path);
  if (amount === undefined) return null;
  return fromWire(amount, currencyOf(value, fallback));
}

/** The bytes a webhook is signed over: `"{t}.{raw body}"`. */
export function signedPayload(timestamp: string, body: Uint8Array): Buffer {
  return Buffer.concat([Buffer.from(timestamp + '.', 'utf8'), Buffer.from(body)]);
}

/** A `Stripe-Signature` header for a body signed at a timestamp with a secret. */
export function signatureHeaderValue(secret: string, timestamp: bigint, body: Uint8Array): string {
  const t = timestamp.toString();
  return `t=${t},v1=${hmacSha256Hex(secret, signedPayload(t, body))}`;
}

/**
 * The timestamp and the `v1` signatures of a `Stripe-Signature` header (other entries are
 * ignored). `ok` is false without a numeric `t`; the list is empty without any `v1`.
 */
export function parseSignatureHeader(header: string): { timestamp: string; signatures: string[]; ok: boolean } {
  let timestamp = '';
  let ok = false;
  const signatures: string[] = [];
  for (const part of header.split(',')) {
    const trimmed = part.trim();
    const eq = trimmed.indexOf('=');
    if (eq === -1) continue;
    const key = trimmed.slice(0, eq);
    const value = trimmed.slice(eq + 1);
    if (key === 't' && value !== '' && /^[0-9]+$/.test(value)) {
      timestamp = value;
      ok = true;
    } else if (key === 'v1' && value !== '') {
      signatures.push(value.toLowerCase());
    }
  }
  return { timestamp, signatures, ok };
}

/**
 * Verify a `Stripe-Signature` header (null: absent) over a body with any of the secrets at `now`
 * (Unix seconds), rejecting timestamps more than `tolerance` seconds away in either direction (0:
 * no check). Returns the signed timestamp; missing_signature (no header, or no `v1`),
 * invalid_signature, stale_callback.
 */
export function verifySignature(
  driver: string,
  header: string | null,
  body: Uint8Array,
  secrets: string[],
  now: bigint,
  tolerance: bigint,
): bigint {
  if (header === null || header.trim() === '') throw errMissingSignature(driver);
  const { timestamp, signatures, ok } = parseSignatureHeader(header);
  if (!ok) throw errInvalidSignature(driver);
  if (signatures.length === 0) throw errMissingSignature(driver);
  const payload = signedPayload(timestamp, body);
  let matched = false;
  for (const secret of secrets) {
    if (secret === '') continue;
    const expected = hmacSha256Hex(secret, payload);
    for (const candidate of signatures) {
      if (hexEq(expected, candidate)) matched = true;
    }
  }
  if (!matched) throw errInvalidSignature(driver);
  const signedAt = BigInt(timestamp);
  if (signedAt > I64_MAX) throw errInvalidSignature(driver);
  const diff = now >= signedAt ? now - signedAt : signedAt - now;
  if (tolerance > 0n && diff > tolerance) throw errStaleCallback(driver);
  return signedAt;
}

function tolerance(config: DriverConfig): bigint {
  const v = config.get('webhook_tolerance');
  if (v !== undefined) {
    const t = v.trim();
    if (/^\d+$/.test(t) && BigInt(t) <= U64_MAX) return BigInt(t);
  }
  return defaultTolerance;
}

/** The Stripe `payment_method_types` value of a method; invalid_request for one Checkout doesn't name. */
export function methodType(method: Method): string {
  switch (method.type) {
    case 'card':
    case 'apple_pay':
    case 'google_pay':
      return 'card';
    case 'link':
      return 'link';
    case 'paypal':
      return 'paypal';
    case 'other':
      return method.value ?? '';
  }
  throw errInvalidRequest(`Stripe Checkout doesn't offer ${methodString(method)}`);
}

function methodOf(kind: string, wallet: string | null): Method {
  switch (kind) {
    case 'card':
      if (wallet === 'apple_pay') return simpleMethod('apple_pay');
      if (wallet === 'google_pay') return simpleMethod('google_pay');
      return cardMethod;
    case 'link':
      return simpleMethod('link');
    case 'paypal':
      return simpleMethod('paypal');
  }
  return otherMethod(kind);
}

function chargeMethod(charge: unknown): Method | null {
  const kind = jsonText(charge, '/payment_method_details/type');
  if (kind === undefined) return null;
  return methodOf(kind, text(charge, '/payment_method_details/card/wallet/type'));
}

/**
 * The status of a PaymentIntent. `session` says whether it belongs to a Checkout Session (the
 * customer may retry a failed attempt on the page, so it stays pending).
 */
export function intentStatus(status: string, session: boolean): Status {
  switch (status) {
    case 'succeeded':
      return 'paid';
    case 'requires_capture':
      return 'authorized';
    case 'canceled':
      return 'cancelled';
    case 'requires_action':
      return 'requires_action';
    case 'requires_payment_method':
      if (!session) return 'failed';
  }
  return 'pending';
}

/** The status of a Checkout Session (with its expanded PaymentIntent, when there is one). */
export function sessionStatus(session: unknown): Status {
  const status = textOr(session, '/status');
  const paid = textOr(session, '/payment_status');
  let result: Status = paid === 'paid' ? 'paid' : status === 'expired' ? 'expired' : 'pending';
  const intent = field(session, 'payment_intent');
  if (intent.found && isObject(intent.value)) {
    switch (textOr(intent.value, '/status')) {
      case 'requires_capture':
        if (result !== 'paid') result = 'authorized';
        break;
      case 'canceled':
        if (result !== 'paid') result = 'cancelled';
        break;
      case 'succeeded':
        result = 'paid';
        break;
    }
  }
  return result;
}

/** A paid charge's refund progress. */
function refundedStatus(charge: unknown, status: Status): Status {
  if (status !== 'paid') return status;
  const amount = integer(charge, '/amount') ?? 0n;
  const refunded = integer(charge, '/amount_refunded') ?? 0n;
  if (refunded === 0n) return status;
  if (amount > 0n && refunded >= amount) return 'refunded';
  return 'partially_refunded';
}

/** The saved card a PaymentIntent set up for later off-session charges. */
function savedCard(intent: unknown): CardToken | null {
  if (textOr(intent, '/setup_future_usage') !== 'off_session') return null;
  const customer = firstText(intent, '/customer/id', '/customer');
  if (customer === null) return null;
  const method = field(intent, 'payment_method');
  if (!method.found) return null;
  let id: string;
  if (isObject(method.value)) {
    const t = jsonText(method.value, '/id');
    if (t === undefined) return null;
    id = t;
  } else {
    if (typeof method.value !== 'string') return null;
    id = method.value;
  }
  const card = newCardToken(id, { provider_customer: customer });
  const details = field(method.value, 'card');
  if (details.found) {
    card.last_four = text(details.value, '/last4');
    card.brand = text(details.value, '/brand');
    const m = unsigned(details.value, '/exp_month');
    if (m !== undefined && m <= 255n) card.expiry_month = Number(m);
    const y = unsigned(details.value, '/exp_year');
    if (y !== undefined && y <= 65535n) card.expiry_year = Number(y);
  }
  return card;
}

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/error/decline_code', '/error/code', '/error/type') ?? '';
  const message = jsonText(body, '/error/message') ?? '';
  return [code, message];
}

function returnUrlWithSession(url: string): string {
  const separator = url.includes('?') ? '&' : '?';
  return url + separator + returnSessionParam + '={CHECKOUT_SESSION_ID}';
}

function cancelUrl(url: string): string {
  const separator = url.includes('?') ? '&' : '?';
  return url + separator + 'cancelled=1';
}

/** Fill inquiry fields from a PaymentIntent (expanded `latest_charge` and `payment_method`). */
function readIntent(inquiry: Inquiry, intent: unknown, fallback: Currency): void {
  inquiry.transaction_id = text(intent, '/id');
  const chargeField = field(intent, 'latest_charge');
  const charge = chargeField.value;
  const hasCharge = chargeField.found && isObject(charge);
  if (inquiry.status === 'paid') {
    inquiry.amount = moneyAt(intent, '/amount_received', fallback);
    if (hasCharge) {
      inquiry.status = refundedStatus(charge, inquiry.status);
      const refunded = moneyAt(charge, '/amount_refunded', fallback);
      inquiry.refunded = refunded !== null && refunded.minor > 0n ? refunded : null;
    }
  }
  if (hasCharge) {
    inquiry.method = chargeMethod(charge);
    inquiry.payer_country = text(charge, '/payment_method_details/card/country');
    const balance = field(charge, 'balance_transaction');
    if (balance.found && isObject(balance.value)) {
      const net = integer(balance.value, '/net');
      const code = jsonText(balance.value, '/currency');
      if (net !== undefined && code !== undefined) {
        const currency = tryCurrency(code);
        if (currency !== undefined) inquiry.settled = fromWire(net, currency);
      }
    }
  }
  const details = field(intent, 'presentment_details');
  if (details.found) {
    const amount = integer(details.value, '/presentment_amount');
    const code = jsonText(details.value, '/presentment_currency');
    if (amount !== undefined && code !== undefined) {
      const currency = tryCurrency(code);
      if (currency !== undefined) inquiry.customer_paid = fromWire(amount, currency);
    }
  }
  inquiry.card = savedCard(intent);
}

function operationStatus(status: string): OperationStatus {
  switch (status) {
    case 'succeeded':
    case 'canceled':
      return 'succeeded';
    case 'failed':
      return 'failed';
  }
  return 'pending';
}

/** The form as a JSON object (the request recorded on the checkout). */
function formJson(form: QueryPair[]): Record<string, string> {
  const out: Record<string, string> = {};
  for (const p of form) out[p.name] = p.value;
  return out;
}

const truncate = (s: string, n: number) => Array.from(s).slice(0, n).join('');

const intentIdOf = (body: unknown) => firstText(body, '/payment_intent/id', '/payment_intent');

interface Line {
  name: string;
  price: Money;
  quantity: number;
}

/** The Stripe driver. */
export class StripeGateway extends BaseGateway {
  constructor() {
    super('stripe');
  }

  private async sessionIntent(ctx: Ctx, config: DriverConfig, session: string): Promise<string | null> {
    const http = new Http(config);
    const h = headers(config);
    const response = http.ensure(await http.get(ctx, base(config) + '/v1/checkout/sessions/' + session, h), errorFields);
    return intentIdOf(response.body);
  }

  private async intentId(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<string> {
    if (payment.transaction_id !== null && payment.transaction_id !== '') return payment.transaction_id;
    const reference = requireProviderReference(payment, config.name);
    if (reference.startsWith('pi_')) return reference;
    const id = await this.sessionIntent(ctx, config, reference);
    if (id === null) throw errInvalidState(payment.reference, 'without a PaymentIntent yet', 'refunded or captured');
    return id;
  }

  private async post(ctx: Ctx, config: DriverConfig, path: string, form: QueryPair[], key: string): Promise<unknown> {
    const http = new Http(config);
    const h = withKey(config, key);
    const response = http.ensure(await http.postForm(ctx, base(config) + path, h, form), errorFields);
    return response.body;
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key', 'webhook_secret'],
      options: ['base_url', 'api_version', 'ui_mode', 'capture', 'adaptive_pricing', 'account_country', 'publishable_key', 'webhook_tolerance'],
      required: ['secret_key', 'webhook_secret'],
    };
  }

  /**
   * Stripe presents most ISO currencies; the minimums are the documented ones. Three-decimal
   * amounts are kept to multiples of 10.
   */
  capabilities(): Capabilities {
    const currencies = currencyFacts();
    currencies.minimums.USD = 50n;
    currencies.minimums.EUR = 50n;
    currencies.minimums.GBP = 30n;
    currencies.minimums.AED = 200n;
    for (const code of ['BHD', 'JOD', 'KWD', 'OMR', 'TND']) currencies.granularity[code] = 10n;
    return {
      operations: [
        Operation.Checkout,
        Operation.Inquire,
        Operation.Refund,
        Operation.Void,
        Operation.Capture,
        Operation.Cancel,
        Operation.Webhook,
        Operation.Return,
        Operation.ChargeSavedCard,
      ],
      methods: ['card', 'apple_pay', 'google_pay', 'link'],
      signature_covers_outcome: true,
      signed_timestamp: true,
      partial_refunds: true,
      currencies,
    };
  }

  /** Create a Checkout Session. */
  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const code = request.amount.currency;
    if (threeDecimal.includes(code)) {
      const country = config.get('account_country');
      if (country === undefined || country.toUpperCase() !== 'AE') {
        throw errInvalidRequest(`Stripe takes ${code} only on UAE accounts (account_country=AE)`);
      }
    }
    const currency = code.toLowerCase();
    const locale = request.language === 'ar' ? 'ar' : 'en';
    const form: QueryPair[] = [
      { name: 'mode', value: 'payment' },
      { name: 'client_reference_id', value: request.reference },
      { name: 'metadata[egypay_reference]', value: request.reference },
      { name: 'payment_intent_data[metadata][egypay_reference]', value: request.reference },
      { name: 'locale', value: locale },
    ];
    // The lines must add up to the attempt's amount: one line for the whole amount otherwise.
    const items = itemsOrTotal(request);
    let sum = 0n;
    let sameCurrency = true;
    for (const item of items) {
      sum += item.unit_price.minor * BigInt(item.quantity);
      sameCurrency = sameCurrency && item.unit_price.currency === request.amount.currency;
    }
    let lines: Line[];
    if (sum === request.amount.minor && sameCurrency) {
      lines = items.map((item) => ({ name: item.name, price: item.unit_price, quantity: item.quantity }));
    } else {
      lines = [{ name: descriptionOr(request, 'Order ' + request.reference), price: request.amount, quantity: 1 }];
    }
    lines.forEach((l, i) => {
      const prefix = `line_items[${i}]`;
      const wire = toWire(l.price);
      let name = truncate(l.name, 250);
      if (name.trim() === '') name = request.reference;
      form.push(
        { name: prefix + '[quantity]', value: String(l.quantity) },
        { name: prefix + '[price_data][currency]', value: currency },
        { name: prefix + '[price_data][unit_amount]', value: wire.toString() },
        { name: prefix + '[price_data][product_data][name]', value: name },
      );
    });
    for (const key of sortedKeys(request.metadata)) {
      const value = request.metadata[key];
      if (typeof value === 'string' && Buffer.byteLength(key, 'utf8') <= 40 && !key.startsWith('egypay_')) {
        form.push({ name: 'metadata[' + key + ']', value: truncate(value, 500) });
      }
    }
    const mode = config.get('ui_mode');
    const embedded = mode === 'embedded_page' || mode === 'embedded';
    if (embedded) {
      form.push({ name: 'ui_mode', value: 'embedded_page' });
      if (request.return_url === null) throw errInvalidRequest('an embedded Stripe Checkout needs a return URL');
      form.push({ name: 'return_url', value: returnUrlWithSession(request.return_url) });
    } else if (request.return_url !== null) {
      form.push(
        { name: 'success_url', value: returnUrlWithSession(request.return_url) },
        { name: 'cancel_url', value: cancelUrl(request.return_url) },
      );
    }
    let seconds = BigInt(request.expires_in ?? 24 * 3600);
    if (seconds < 1800n) seconds = 1800n;
    if (seconds > 24n * 3600n) seconds = 24n * 3600n;
    const expires = BigInt(unixNow(ctx)) + seconds;
    form.push({ name: 'expires_at', value: expires.toString() });
    const providerCustomer = request.options.provider_customer;
    const save = optionBool(request, 'save_card');
    if (typeof providerCustomer === 'string') {
      form.push({ name: 'customer', value: providerCustomer });
    } else {
      if (request.customer.email !== '') form.push({ name: 'customer_email', value: request.customer.email });
      if (save) form.push({ name: 'customer_creation', value: 'always' });
    }
    if (save) form.push({ name: 'payment_intent_data[setup_future_usage]', value: 'off_session' });
    if (config.get('capture') === 'manual') {
      form.push({ name: 'payment_intent_data[capture_method]', value: 'manual' });
    }
    const adaptive = config.get('adaptive_pricing');
    if (adaptive === 'false' || adaptive === '0' || adaptive === 'off') {
      form.push({ name: 'adaptive_pricing[enabled]', value: 'false' });
    }
    const types: string[] = [];
    for (const method of request.methods) {
      const kind = methodType(method);
      if (!types.includes(kind)) types.push(kind);
    }
    types.forEach((kind, i) => form.push({ name: `payment_method_types[${i}]`, value: kind }));
    const http = new Http(config);
    const h = withKey(config, 'egypay:' + request.reference + ':checkout');
    const response = http.ensure(await http.postForm(ctx, base(config) + '/v1/checkout/sessions', h, form), errorFields);
    const session = jsonText(response.body, '/id');
    if (session === undefined) throw errDecode(config.name, 'the session has no id');
    let action: Action;
    if (embedded) {
      action = hostedSession(
        textOr(response.body, '/client_secret'),
        '',
        'https://js.stripe.com/v3/',
        config.get('publishable_key') ?? null,
      );
    } else {
      const url = jsonText(response.body, '/url');
      if (url === undefined) throw errDecode(config.name, 'the session has no url');
      action = redirect(url);
    }
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: session,
      status: 'pending',
      action,
      amount: request.amount,
      raw_request: http.redact(formJson(form)),
      raw_response: http.redact(response.body),
    };
  }

  /** Read a PaymentIntent (`pi_…`) or a Checkout Session with its PaymentIntent expanded. */
  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const id = requireProviderReference(payment, config.name);
    const http = new Http(config);
    const fallback = payment.amount.currency;
    const h = headers(config);
    if (id.startsWith('pi_')) {
      const response = http.ensure(
        await http.get(ctx, base(config) + '/v1/payment_intents/' + id, h, [
          { name: 'expand[]', value: 'latest_charge.balance_transaction' },
          { name: 'expand[]', value: 'payment_method' },
        ]),
        errorFields,
      );
      const intent = response.body;
      const raw = textOr(intent, '/status');
      const inquiry = newInquiry(intentStatus(raw, false), raw);
      inquiry.reference = text(intent, '/metadata/egypay_reference');
      inquiry.provider_reference = id;
      readIntent(inquiry, intent, fallback);
      inquiry.raw = http.redact(intent);
      return inquiry;
    }
    const response = http.ensure(
      await http.get(ctx, base(config) + '/v1/checkout/sessions/' + id, h, [
        { name: 'expand[]', value: 'payment_intent' },
        { name: 'expand[]', value: 'payment_intent.latest_charge.balance_transaction' },
        { name: 'expand[]', value: 'payment_intent.payment_method' },
      ]),
      errorFields,
    );
    const session = response.body;
    const raw = textOr(session, '/status') + ':' + textOr(session, '/payment_status');
    const inquiry = newInquiry(sessionStatus(session), raw);
    inquiry.reference = firstText(session, '/metadata/egypay_reference', '/client_reference_id');
    inquiry.provider_reference = id;
    const intent = field(session, 'payment_intent');
    if (intent.found && isObject(intent.value)) {
      readIntent(inquiry, intent.value, fallback);
    } else if (inquiry.status === 'paid') {
      inquiry.amount = moneyAt(session, '/amount_total', fallback);
    }
    inquiry.raw = http.redact(session);
    return inquiry;
  }

  /** Refund part or all of the payment's PaymentIntent. */
  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const intent = await this.intentId(ctx, config, payment);
    const wire = toWire(request.amount);
    const form: QueryPair[] = [
      { name: 'payment_intent', value: intent },
      { name: 'amount', value: wire.toString() },
      { name: 'metadata[egypay_reference]', value: payment.reference },
      { name: 'metadata[egypay_refund]', value: request.refund_reference },
    ];
    if (request.reason !== null) {
      switch (request.reason) {
        case 'duplicate':
        case 'fraudulent':
        case 'requested_by_customer':
          form.push({ name: 'reason', value: request.reason });
      }
    }
    const body = await this.post(ctx, config, '/v1/refunds', form, 'egypay:' + request.refund_reference + ':refund');
    let status: OperationStatus = 'pending';
    switch (textOr(body, '/status')) {
      case 'succeeded':
        status = 'succeeded';
        break;
      case 'failed':
      case 'canceled':
        status = 'failed';
        break;
    }
    return { status, provider_id: text(body, '/id'), amount: request.amount, raw: new Http(config).redact(body) };
  }

  /** Cancel the payment's PaymentIntent. */
  override async void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const intent = await this.intentId(ctx, config, payment);
    const body = await this.post(ctx, config, '/v1/payment_intents/' + intent + '/cancel', [], 'egypay:' + payment.reference + ':cancel');
    return {
      status: operationStatus(textOr(body, '/status')),
      provider_id: text(body, '/id'),
      amount: payment.amount,
      raw: new Http(config).redact(body),
    };
  }

  /** Capture an authorised PaymentIntent. */
  override async capture(ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money): Promise<OperationResult> {
    const intent = await this.intentId(ctx, config, payment);
    const w = toWire(amount).toString();
    const body = await this.post(
      ctx,
      config,
      '/v1/payment_intents/' + intent + '/capture',
      [{ name: 'amount_to_capture', value: w }],
      'egypay:' + payment.reference + ':capture:' + w,
    );
    return {
      status: operationStatus(textOr(body, '/status')),
      provider_id: text(body, '/id'),
      amount,
      raw: new Http(config).redact(body),
    };
  }

  /** Expire an open Checkout Session (a PaymentIntent is voided). */
  override async cancel(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const id = requireProviderReference(payment, config.name);
    if (id.startsWith('pi_')) return this.void(ctx, config, payment);
    const body = await this.post(ctx, config, '/v1/checkout/sessions/' + id + '/expire', [], 'egypay:' + payment.reference + ':cancel');
    return {
      status: textOr(body, '/status') === 'expired' ? 'succeeded' : 'failed',
      provider_id: text(body, '/id'),
      amount: payment.amount,
      raw: new Http(config).redact(body),
    };
  }

  /** Charge a saved card off-session with a confirmed PaymentIntent. */
  override async chargeSaved(ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken): Promise<Checkout> {
    if (card.provider_customer === null) throw errInvalidRequest('a saved Stripe card needs its customer');
    const wire = toWire(request.amount);
    const form: QueryPair[] = [
      { name: 'amount', value: wire.toString() },
      { name: 'currency', value: request.amount.currency.toLowerCase() },
      { name: 'customer', value: card.provider_customer },
      { name: 'payment_method', value: card.token },
      { name: 'off_session', value: 'true' },
      { name: 'confirm', value: 'true' },
      { name: 'metadata[egypay_reference]', value: request.reference },
      { name: 'metadata[egypay_flow]', value: 'off_session' },
    ];
    const http = new Http(config);
    const h = withKey(config, 'egypay:' + request.reference + ':charge');
    const response = http.ensure(await http.postForm(ctx, base(config) + '/v1/payment_intents', h, form), errorFields);
    const intent = response.body;
    const id = jsonText(intent, '/id');
    if (id === undefined) throw errDecode(config.name, 'the payment intent has no id');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: id,
      status: intentStatus(textOr(intent, '/status'), false),
      action: awaitApproval('card', null),
      amount: request.amount,
      raw_request: http.redact(formJson(form)),
      raw_response: http.redact(response.body),
    };
  }

  /** Verify the `Stripe-Signature` header and normalise the event. */
  async parseWebhook(ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const secret = config.secret('webhook_secret');
    const secrets = secret.split(',').map((s) => s.trim());
    const header = request.header(signatureHeader) ?? null;
    const signedAt = verifySignature(config.name, header, request.body, secrets, BigInt(unixNow(ctx)), tolerance(config));
    const event = request.json(config.name);
    return parseEvent(config, event, signedAt);
  }

  /** A `Stripe-Signature` header is present. */
  override claimsWebhook(request: IncomingRequest): boolean {
    return request.header(signatureHeader) !== undefined;
  }

  override webhookTolerance(): bigint {
    return defaultTolerance;
  }

  /** The session id from the return; unsigned: it only names the session to ask about. */
  override async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const id = request.fields().get(returnSessionParam);
    const out: ReturnOutcome = { reference: null, provider_reference: null, verified: false };
    if (id !== undefined && id !== '' && !id.includes('{')) out.provider_reference = id;
    return out;
  }
}

/** The release train of an API version (`2026-12-16.endive` is `endive`). */
function train(version: string): string {
  const i = version.lastIndexOf('.');
  return i >= 0 ? version.slice(i + 1) : version;
}

const intentEvents = [
  'payment_intent.succeeded',
  'payment_intent.payment_failed',
  'payment_intent.canceled',
  'payment_intent.requires_action',
  'payment_intent.amount_capturable_updated',
];

/** Normalise a verified event. */
function parseEvent(config: DriverConfig, event: unknown, signedAt: bigint): WebhookEvent {
  const objectFound = pointer(event, '/data/object');
  const object = objectFound.value;
  if (textOr(event, '/object') === 'v2.core.event' || !objectFound.found) {
    throw errConfig(`${config.name}: a thin Stripe event; the webhook endpoint must send snapshot events`);
  }
  const pinned = config.getOr('api_version', apiVersion);
  const version = jsonText(event, '/api_version');
  if (version !== undefined && train(version) !== train(pinned)) {
    throw errInvalidRequest(
      `${config.name}: the webhook endpoint renders events with API version ${version}, not the ${train(pinned)} release train egypay pins`,
    );
  }
  const id = textOr(event, '/id');
  const kindName = textOr(event, '/type');
  const fallback = 'USD';
  let kind: WebhookKind = 'payment';
  let status: Status;
  if (kindName === 'checkout.session.completed' || kindName === 'checkout.session.async_payment_succeeded') {
    status = sessionStatus(object);
  } else if (kindName === 'checkout.session.async_payment_failed') {
    status = 'failed';
  } else if (kindName === 'checkout.session.expired') {
    status = 'expired';
  } else if (intentEvents.includes(kindName)) {
    // A failed attempt inside a Checkout Session can be retried on the page; only an off-session
    // charge fails for good.
    const offSession = textOr(object, '/metadata/egypay_flow') === 'off_session';
    if (kindName === 'payment_intent.payment_failed' && offSession) status = 'failed';
    else status = intentStatus(textOr(object, '/status'), !offSession);
  } else if (kindName === 'charge.refunded') {
    kind = 'refund';
    status = refundedStatus(object, 'paid');
  } else if (kindName.startsWith('refund.')) {
    kind = 'refund';
    status = 'paid';
  } else if (kindName.startsWith('charge.dispute.')) {
    kind = 'dispute';
    status = 'paid';
  } else {
    status = 'pending';
  }
  const parsed = newWebhookEvent(config.name, status, kindName, 'stripe:' + id);
  if (id === '') parsed.event_key = `stripe:${kindName}:${signedAt}`;
  parsed.kind = kind;
  parsed.signed_at = signedAt;
  switch (textOr(object, '/object')) {
    case 'checkout.session':
      parsed.reference = firstText(object, '/metadata/egypay_reference', '/client_reference_id');
      parsed.provider_reference = text(object, '/id');
      parsed.transaction_id = intentIdOf(object);
      if (status === 'paid') parsed.amount = moneyAt(object, '/amount_total', fallback);
      break;
    case 'payment_intent':
      parsed.reference = text(object, '/metadata/egypay_reference');
      parsed.transaction_id = text(object, '/id');
      if (status === 'paid') parsed.amount = moneyAt(object, '/amount_received', fallback);
      else if (status === 'authorized') parsed.amount = moneyAt(object, '/amount_capturable', fallback);
      break;
    case 'charge':
      parsed.transaction_id = text(object, '/payment_intent');
      parsed.reference = text(object, '/metadata/egypay_reference');
      if (kind === 'refund') parsed.amount = moneyAt(object, '/amount_refunded', fallback);
      break;
    case 'refund':
      parsed.transaction_id = text(object, '/payment_intent');
      parsed.reference = text(object, '/metadata/egypay_reference');
      break;
    case 'dispute':
      parsed.transaction_id = text(object, '/payment_intent');
      parsed.dispute = { id: textOr(object, '/id'), state: textOr(object, '/status'), reason: text(object, '/reason') };
      parsed.amount = moneyAt(object, '/amount', fallback);
      break;
  }
  parsed.raw = redactedValue(event, config.secretValues());
  return parsed;
}

export const constructors: Record<string, () => Gateway> = {
  stripe: () => new StripeGateway(),
};
