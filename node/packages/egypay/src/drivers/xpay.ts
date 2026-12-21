/**
 * XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
 * inquiry, refunds, cancelling an uncaptured payment, and `XPay-Signature` webhooks.
 *
 * Credentials: `secret_key` (sent as `Authorization: Bearer`) and `webhook_secret` (the
 * endpoint's signing secret). Options: `base_url`, `api_version` (the `X-API-Version` header),
 * `webhook_tolerance` (seconds a webhook's signed timestamp may be off, `0` turns the check off).
 *
 * The signature covers the whole raw body and a timestamp, so a verified `checkout.session.*`
 * event settles the payment directly. Amounts are in minor units.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  bnpl,
  card,
  currencyFacts,
  customerFullName,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  errStaleCallback,
  firstText as jsonFirstText,
  itemsOrTotal,
  methodString,
  newInquiry,
  newWebhookEvent,
  otherMethod,
  parseCurrency,
  pointer,
  redactedValue,
  redirect,
  requireProviderReference,
  requireTransactionId,
  simpleMethod,
  text as jsonText,
  unixNow,
  type Capabilities,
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
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
  type WebhookKind,
} from '../gateway/index.js';
import { hexEq, hmacSha256Hex } from '../signature/index.js';

/** The webhook signature header: `t=<unix seconds>,v1=<hex>`. */
export const signatureHeader = 'xpay-signature';

/** The API version the driver is written against (sent as `X-API-Version`). */
export const apiVersion = '2026-12-10';

/** The replay window XPay's webhook docs ask receivers to enforce, in seconds. */
export const defaultTolerance = 300n;

/** The query parameter added to the return URL (XPay fills in `{CHECKOUT_SESSION_ID}`). */
export const returnSessionParam = 'session_id';

const host = 'https://api.xpay.app';
const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);
const U64_MAX = 2n ** 64n - 1n;

const base = (config: DriverConfig) => config.baseUrl(host, host);

function headers(config: DriverConfig): Header[] {
  const key = config.secret('secret_key');
  return [
    { name: 'Authorization', value: 'Bearer ' + key },
    { name: 'X-API-Version', value: config.getOr('api_version', apiVersion) },
  ];
}

/** The bytes a webhook is signed over: `"{t}.{raw body}"`. */
export function signedPayload(timestamp: string, body: Buffer | Uint8Array): Buffer {
  return Buffer.concat([Buffer.from(timestamp + '.', 'utf8'), Buffer.from(body)]);
}

/** The `XPay-Signature` header for a body signed at a timestamp with a secret. */
export function signatureHeaderFor(secret: string, timestamp: bigint, body: Buffer | Uint8Array): string {
  const t = timestamp.toString();
  return 't=' + t + ',v1=' + hmacSha256Hex(secret, signedPayload(t, body));
}

const allDigits = (s: string) => /^[0-9]*$/.test(s);

/**
 * An `XPay-Signature` header's timestamp and `v1` signatures (several during a secret
 * rotation); undefined when either part is missing or the timestamp isn't digits.
 */
export function parseSignatureHeader(header: string): { timestamp: string; signatures: string[] } | undefined {
  let timestamp = '';
  let found = false;
  const signatures: string[] = [];
  for (const part of header.split(',')) {
    const trimmed = part.trim();
    const eq = trimmed.indexOf('=');
    if (eq === -1) continue;
    const key = trimmed.slice(0, eq);
    const value = trimmed.slice(eq + 1);
    if (key === 't' && value !== '' && allDigits(value)) {
      timestamp = value;
      found = true;
    } else if (key === 'v1' && value !== '') {
      signatures.push(value.toLowerCase());
    }
  }
  if (!found || signatures.length === 0) return undefined;
  return { timestamp, signatures };
}

/** The XPay `paymentMethodTypes` value of a method (invalid_request when XPay doesn't offer it). */
export function methodType(method: Method): string {
  switch (method.type) {
    case 'card':
      return 'card';
    case 'fawry_reference':
      return 'fawry';
    case 'bnpl':
      if (method.provider === 'valu' || method.provider === 'any') return 'valu';
      break;
    case 'apple_pay':
      return 'apple_pay';
    case 'other':
      return method.value ?? '';
  }
  throw errInvalidRequest(
    `XPay checkout sessions don't offer ${methodString(method)} (card, fawry, valu, apple_pay)`,
  );
}

function methodOf(value: string): Method {
  const lower = value.toLowerCase();
  switch (lower) {
    case 'card':
      return card;
    case 'fawry':
      return simpleMethod('fawry_reference');
    case 'valu':
      return bnpl('valu');
    case 'apple_pay':
      return simpleMethod('apple_pay');
  }
  return otherMethod(lower);
}

/**
 * A Checkout Session's status: `paymentStatus` says whether the money arrived, `status` whether
 * the customer is done (`complete` + `unpaid` is a Fawry reference still to be paid).
 */
export function sessionStatus(status: string, paymentStatus: string): Status {
  if (paymentStatus.toLowerCase() === 'paid') return 'paid';
  if (status.toLowerCase() === 'expired') return 'expired';
  return 'pending';
}

const textOr = (value: unknown, path: string): string => jsonText(value, path) ?? '';
const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

/** An integer JSON number at a pointer. */
function integer(value: unknown, path: string): bigint | undefined {
  const v = pointer(value, path).value;
  if (!(v instanceof JsonNumber)) return undefined;
  const n = v.toBigInt();
  if (n === undefined || n > I64_MAX || n < I64_MIN) return undefined;
  return n;
}

const pointerOrNull = (value: unknown, path: string): unknown => pointer(value, path).value ?? null;

/**
 * The status a session reports once its payment intent and latest charge are read: a
 * `requires_capture` intent is authorised, a `canceled` one cancelled, and refunds come from the
 * charge's `amountRefunded`.
 */
function settledStatus(session: unknown): Status {
  let status = sessionStatus(textOr(session, '/status'), textOr(session, '/paymentStatus'));
  const intent = pointerOrNull(session, '/paymentIntent');
  switch (textOr(intent, '/status').toLowerCase()) {
    // `2026-06-01` writes `UNCAPTURED`.
    case 'requires_capture':
    case 'uncaptured':
      if (status !== 'paid') status = 'authorized';
      break;
    case 'canceled':
    case 'cancelled':
      if (status !== 'paid') status = 'cancelled';
      break;
  }
  if (status === 'paid') {
    const charge = pointerOrNull(intent, '/latestCharge');
    const amount = integer(charge, '/amount') ?? 0n;
    const refunded = integer(charge, '/amountRefunded') ?? 0n;
    if (refunded > 0n) status = amount > 0n && refunded >= amount ? 'refunded' : 'partially_refunded';
  }
  return status;
}

function currencyOf(value: unknown, fallback: Currency): Currency {
  const code = jsonText(value, '/currency');
  if (code !== undefined) {
    try {
      return parseCurrency(code);
    } catch {
      // fall back
    }
  }
  return fallback;
}

/** What the customer paid for the goods: `amountTotal` less a passed-through platform fee. */
function sessionAmount(session: unknown, fallback: Currency): Money | null {
  const total = integer(session, '/amountTotal');
  if (total === undefined) return null;
  const fee = integer(session, '/totalDetails/amountPlatformFee') ?? 0n;
  return { minor: BigInt.asIntN(64, total - fee), currency: currencyOf(session, fallback) };
}

function sessionMethod(session: unknown): Method | null {
  const kind = jsonFirstText(
    session,
    '/paymentIntent/paymentMethod/type',
    '/paymentIntent/latestCharge/paymentMethodDetails/type',
  );
  return kind === undefined ? null : methodOf(kind);
}

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/error/code', '/error/type') ?? '';
  const message = jsonFirstText(body, '/error/message', '/message') ?? '';
  return [code, message];
}

function returnUrlWithSession(url: string): string {
  const separator = url.includes('?') ? '&' : '?';
  return url + separator + returnSessionParam + '={CHECKOUT_SESSION_ID}';
}

function tolerance(config: DriverConfig): bigint {
  const v = config.get('webhook_tolerance');
  if (v !== undefined) {
    const t = v.trim();
    if (/^\+?\d+$/.test(t)) {
      const n = BigInt(t);
      if (n <= U64_MAX) return n;
    }
  }
  return defaultTolerance;
}

const truncate = (s: string, n: number) => Array.from(s).slice(0, n).join('');

/** XPay. */
export class XpayGateway extends BaseGateway {
  constructor() {
    super('xpay');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key', 'webhook_secret'],
      options: ['base_url', 'api_version', 'webhook_tolerance'],
      required: ['secret_key', 'webhook_secret'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'void', 'webhook'],
      methods: ['card', 'fawry_reference', 'bnpl', 'apple_pay'],
      signature_covers_outcome: true,
      signed_timestamp: true,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const hdrs = headers(config);
    const currency = request.amount.currency;
    const types: string[] = [];
    for (const method of request.methods) {
      const kind = methodType(method);
      if (!types.includes(kind)) types.push(kind);
    }
    const metadata: Record<string, unknown> = { ...request.metadata, reference: request.reference };
    let afterCompletion: Record<string, unknown> = { type: 'hosted_confirmation' };
    if (request.return_url !== null) {
      afterCompletion = { type: 'redirect', redirect: { url: returnUrlWithSession(request.return_url) } };
    }
    const customer = request.customer;
    const details: Record<string, unknown> = {};
    const name = customerFullName(customer);
    if (name.trim() !== '') details.name = name;
    if (customer.email !== '') details.email = customer.email;
    if (customer.phone !== '') details.phone = customer.phone;
    const lineItems = itemsOrTotal(request).map((item) => ({
      quantity: item.quantity,
      priceData: {
        currency,
        unitAmount: item.unit_price.minor,
        productData: { name: truncate(item.name, 255) },
      },
    }));
    const body: Record<string, unknown> = {
      mode: 'payment',
      uiMode: 'hosted',
      currency,
      lineItems,
      afterCompletion,
      locale: request.language === 'ar' ? 'ar' : 'en',
      metadata,
    };
    if (Object.keys(details).length > 0) body.customerDetails = details;
    if (customer.id !== null) body.externalCustomerId = customer.id;
    if (types.length > 0) body.paymentMethodTypes = types;
    if (request.expires_in !== null) {
      // XPay's minimum is 30 minutes.
      const minutes = Math.ceil(request.expires_in / 60);
      body.expiresAfterMinutes = Math.max(minutes, 30);
    }
    if (request.idempotency_key !== null) hdrs.push({ name: 'Idempotency-Key', value: request.idempotency_key });
    const http = new Http(config);
    const response = http.ensure(await http.postJson(ctx, base(config) + '/checkout/sessions', hdrs, body), errorFields);
    const session = jsonText(response.body, '/id');
    if (session === undefined) throw errDecode(config.name, 'the session has no id');
    const url = jsonText(response.body, '/url');
    if (url === undefined) throw errDecode(config.name, 'the session has no url');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: session,
      status: 'pending',
      action: redirect(url),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const sessionId = requireProviderReference(payment, config.name);
    const hdrs = headers(config);
    const http = new Http(config);
    const response = http.ensure(await http.get(ctx, base(config) + '/checkout/sessions/' + sessionId, hdrs), errorFields);
    const session = response.body;
    const rawStatus = textOr(session, '/status') + ':' + textOr(session, '/paymentStatus');
    const inquiry = newInquiry(settledStatus(session), rawStatus);
    inquiry.reference = text(session, '/metadata/reference') ?? payment.reference;
    inquiry.provider_reference = sessionId;
    inquiry.transaction_id = firstText(session, '/paymentIntentId', '/paymentIntent/id');
    inquiry.amount = sessionAmount(session, payment.amount.currency);
    inquiry.method = sessionMethod(session);
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const intent = requireTransactionId(payment, config.name);
    const body: Record<string, unknown> = {
      paymentIntentId: intent,
      amount: request.amount.minor,
      reason: 'requested_by_customer',
      metadata: { reference: payment.reference, refund: request.refund_reference },
    };
    if (request.reason !== null) body.description = truncate(request.reason, 500);
    const hdrs = headers(config);
    hdrs.push({ name: 'Idempotency-Key', value: request.refund_reference });
    const http = new Http(config);
    const response = http.ensure(await http.postJson(ctx, base(config) + '/refunds', hdrs, body), errorFields);
    let status: OperationStatus = 'pending';
    switch (textOr(response.body, '/status').toLowerCase()) {
      case 'succeeded':
        status = 'succeeded';
        break;
      case 'failed':
      case 'canceled':
      case 'cancelled':
        status = 'failed';
        break;
    }
    return { status, provider_id: text(response.body, '/id'), amount: request.amount, raw: http.redact(response.body) };
  }

  override async void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const intent = requireTransactionId(payment, config.name);
    const hdrs = headers(config);
    const http = new Http(config);
    const body = { cancellationReason: 'requested_by_customer' };
    const response = http.ensure(
      await http.postJson(ctx, base(config) + '/payment-intents/' + intent + '/cancel', hdrs, body),
      errorFields,
    );
    let status: OperationStatus = 'failed';
    switch (textOr(response.body, '/status').toLowerCase()) {
      case 'canceled':
      case 'cancelled':
        status = 'succeeded';
        break;
      case 'processing':
        status = 'pending';
        break;
    }
    return { status, provider_id: text(response.body, '/id'), amount: payment.amount, raw: http.redact(response.body) };
  }

  async parseWebhook(ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const secret = config.secret('webhook_secret');
    const header = request.header(signatureHeader);
    if (header === undefined || header.trim() === '') throw errMissingSignature(config.name);
    const parsedHeader = parseSignatureHeader(header);
    if (parsedHeader === undefined) throw errInvalidSignature(config.name);
    const { timestamp, signatures } = parsedHeader;
    const expected = hmacSha256Hex(secret, signedPayload(timestamp, request.body));
    let matched = false;
    for (const candidate of signatures) {
      if (hexEq(expected, candidate)) {
        matched = true;
        break;
      }
    }
    if (!matched) throw errInvalidSignature(config.name);
    const signedAt = BigInt(timestamp);
    if (signedAt > I64_MAX) throw errInvalidSignature(config.name);
    const window = tolerance(config);
    if (window > 0n) {
      const current = BigInt(unixNow(ctx));
      const diff = current >= signedAt ? current - signedAt : signedAt - current;
      if (diff > window) throw errStaleCallback(config.driver);
    }

    const event = request.json(config.name);
    const id = textOr(event, '/id');
    const kindName = textOr(event, '/type');
    const object = pointerOrNull(event, '/data/object');
    const fallback = 'EGP';
    let kind: WebhookKind = 'payment';
    let status: Status = 'pending';
    if (kindName === 'checkout.session.completed' || kindName === 'checkout.session.async_payment_succeeded') {
      status = settledStatus(object);
    } else if (kindName === 'checkout.session.async_payment_failed') {
      status = 'failed';
    } else if (kindName === 'checkout.session.expired') {
      status = 'expired';
    } else if (kindName === 'payment_intent.canceled') {
      status = 'cancelled';
    } else if (kindName === 'charge.refunded') {
      const amount = integer(object, '/amount') ?? 0n;
      const refunded = integer(object, '/amountRefunded') ?? 0n;
      kind = 'refund';
      status = amount > 0n && refunded >= amount ? 'refunded' : 'partially_refunded';
    } else if (kindName.startsWith('refund.')) {
      // A refund that failed or is still in flight leaves the payment as it was.
      kind = 'refund';
      status = 'paid';
    }
    // Everything else (a failed attempt the customer may retry, customer and catalog events)
    // changes nothing.
    const parsed = newWebhookEvent(config.name, status, kindName, id);
    if (id === '') parsed.event_key = kindName + ':' + signedAt.toString();
    parsed.kind = kind;
    parsed.signed_at = signedAt;
    switch (textOr(object, '/object')) {
      case 'checkout.session':
        parsed.reference = text(object, '/metadata/reference');
        parsed.provider_reference = text(object, '/id');
        parsed.transaction_id = firstText(object, '/paymentIntentId', '/paymentIntent/id');
        parsed.amount = sessionAmount(object, fallback);
        parsed.method = sessionMethod(object);
        break;
      case 'payment_intent':
        parsed.reference = text(object, '/metadata/reference');
        parsed.provider_reference = text(object, '/checkoutSessionId');
        parsed.transaction_id = text(object, '/id');
        break;
      case 'charge':
        parsed.transaction_id = text(object, '/paymentIntentId');
        if (kind === 'refund') {
          const minor = integer(object, '/amountRefunded');
          if (minor !== undefined) parsed.amount = { minor, currency: currencyOf(object, fallback) };
        }
        break;
      case 'refund':
        parsed.transaction_id = text(object, '/paymentIntentId');
        break;
    }
    parsed.raw = redactedValue(event, config.secretValues());
    return parsed;
  }

  /** XPay signs nothing on the return; it only says which session to ask about. */
  override async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const fields = request.fields();
    const out: ReturnOutcome = { reference: null, provider_reference: null, verified: false };
    const id = fields.get(returnSessionParam);
    if (id !== undefined && id !== '' && !id.includes('{')) out.provider_reference = id;
    return out;
  }
}

export const constructors: Record<string, () => Gateway> = {
  xpay: () => new XpayGateway(),
};
