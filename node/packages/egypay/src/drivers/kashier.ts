/**
 * Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the
 * orders API, `x-kashier-signature` webhooks and signed redirects.
 *
 * Credentials: `secret_key` (the `Authorization` header), `api_key` (the "Payment API key": the
 * `api-key` header and the key of every Kashier signature). Options: `merchant_id`, `base_url`,
 * `fep_url`, `save_card_mode`, `token_interaction_source`.
 *
 * A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
 * transaction id this driver reports is `"{kashierOrderId}:{transactionId}"`, or just the order
 * id when Kashier gives no transaction id; without one Kashier refunds the order's pay
 * transaction.
 *
 * Saved cards: a checkout with `save_card` asks the session to save the card under the
 * customer's id. Once an inquiry finds the payment paid, the card is read from Kashier's
 * transaction record and kept only if the customer's saved-card list holds it. A saved card is
 * charged with the pay-with-token API; such a charge has no session, its provider reference is
 * Kashier's order id.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  awaitApproval,
  bnpl,
  card,
  compareKeys,
  currencyFacts,
  encodeJson,
  errConfig,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  hostedSession,
  isObject,
  moneyDecimal,
  moneyFromJsonMajor,
  newCardToken,
  newInquiry,
  newWebhookEvent,
  now,
  numberText,
  otherMethod,
  parseCurrency,
  pointer,
  redactedValue,
  redirect,
  requireTransactionId,
  simpleMethod,
  text as jsonText,
  valueText,
  wallet,
  type Action,
  type Capabilities,
  type CardToken,
  type Checkout,
  type CheckoutRequest,
  type ConfigKeys,
  type Ctx,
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
import { hexEq, hmacSha256Hex, rfc3986 } from '../signature/index.js';

/** The webhook signature header. */
export const signatureHeader = 'x-kashier-signature';

/** The redirect parameters Kashier signs, in order. */
export const redirectFields = [
  'paymentStatus', 'cardDataToken', 'maskedCard', 'merchantOrderId', 'orderId', 'cardBrand',
  'orderReference', 'transactionId', 'amount', 'currency',
];

/**
 * The webhook fields that must be in `signatureKeys`: everything used to locate and settle the
 * payment. A webhook that doesn't sign them is rejected.
 */
export const signedWebhookKeys = ['amount', 'currency', 'kashierOrderId', 'merchantOrderId', 'status'];

const api = (config: DriverConfig) => config.baseUrl('https://test-api.kashier.io', 'https://api.kashier.io');

function fep(config: DriverConfig): string {
  const u = config.get('fep_url') ?? (config.mode === 'live' ? 'https://fep.kashier.io' : 'https://test-fep.kashier.io');
  return u.replace(/\/+$/, '');
}

const asciiUpper = (s: string) => s.replace(/[a-z]+/g, (m) => m.toUpperCase());
const asciiLower = (s: string) => s.replace(/[A-Z]+/g, (m) => m.toLowerCase());
const asciiEqualFold = (a: string, b: string) => asciiLower(a) === asciiLower(b);

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

/**
 * The order hash Kashier's hosted page and Direct API check:
 * `hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))`, with
 * `.{customer_reference}` appended when the payment saves or uses a card token.
 */
export function orderHash(
  apiKey: string,
  merchantId: string,
  order: string,
  amount: string,
  currency: string,
  customerReference: string | null,
): string {
  let path = `/?payment=${merchantId}.${order}.${amount}.${currency}`;
  if (customerReference !== null) path += '.' + customerReference;
  return hmacSha256Hex(apiKey, path);
}

/**
 * The `Kashier-Hash` of the saved-card (tokenization) API:
 * `hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer_reference}"))`.
 */
export function tokenizationHash(apiKey: string, merchantId: string, customerReference: string): string {
  return hmacSha256Hex(apiKey, '/?tokenization=' + merchantId + '.' + customerReference);
}

/**
 * Whether value is a Kashier order id (a UUID) rather than a payment session id: a saved-card
 * charge has no session, and its provider reference is the order id.
 */
export function isOrderId(value: string): boolean {
  const parts = value.split('-');
  if (parts.length !== 5) return false;
  const lengths = [8, 4, 4, 4, 12];
  return parts.every((part, i) => part.length === lengths[i] && /^[0-9a-fA-F]*$/.test(part));
}

function stringKeys(data: unknown): string[] {
  const v = pointer(data, '/signatureKeys').value;
  if (!Array.isArray(v)) return [];
  return v.filter((k): k is string => typeof k === 'string');
}

/**
 * The string a webhook is signed over: `data.signatureKeys` sorted, `key=rfc3986(value)` joined
 * with `&`.
 */
export function webhookSignatureString(data: unknown): string {
  const keys = stringKeys(data).sort(compareKeys);
  const obj = isObject(data) ? data : {};
  return keys
    .map((key) => {
      const value = Object.prototype.hasOwnProperty.call(obj, key) ? signedText(obj[key]) : '';
      return key + '=' + rfc3986(value);
    })
    .join('&');
}

const I64_MIN = -(2n ** 63n);
const U64_MAX = 2n ** 64n - 1n;

/**
 * A value as Kashier's Node servers write it into the signed string: whole numbers without a
 * fraction (`100.0` is `100`), everything else as valueText.
 */
function signedText(value: unknown): string {
  if (value instanceof JsonNumber) {
    const t = value.text;
    const isInt = /^-?\d+$/.test(t) && BigInt(t) >= I64_MIN && BigInt(t) <= U64_MAX;
    if (!isInt) {
      const f = Number(t);
      if (Number.isFinite(f) && f === Math.trunc(f) && Math.abs(f) < 1e15) return String(Math.trunc(f) + 0);
    }
  }
  return valueText(value);
}

function headers(config: DriverConfig): Header[] {
  const secret = config.secret('secret_key');
  const apiKey = config.secret('api_key');
  return [
    { name: 'Authorization', value: secret },
    { name: 'api-key', value: apiKey },
  ];
}

function allowedMethods(methods: Method[]): string | undefined {
  const out: string[] = [];
  for (const method of methods) {
    let value: string;
    switch (method.type) {
      case 'card':
      case 'meeza':
        value = 'card';
        break;
      case 'wallet':
        value = 'wallet';
        break;
      case 'bank_installments':
        value = 'bank_installments';
        break;
      case 'bnpl':
        value = method.provider === 'valu' ? 'bnpl[valu]' : 'bnpl';
        break;
      case 'apple_pay':
        value = 'apple_pay';
        break;
      case 'instapay':
        value = 'instapay';
        break;
      case 'other':
        value = method.value ?? '';
        break;
      default:
        continue;
    }
    if (!out.includes(value)) out.push(value);
  }
  return out.length === 0 ? undefined : out.join(',');
}

/** A Kashier session or transaction status as a payment status. */
export function statusOf(raw: string): Status {
  switch (asciiUpper(raw)) {
    case 'PAID':
    case 'SUCCESS':
    case 'SUCCESSFUL':
    case 'CAPTURED':
      return 'paid';
    case 'AUTHORIZED':
      return 'authorized';
    case 'REFUNDED':
      return 'refunded';
    case 'PARTIALLY_REFUNDED':
      return 'partially_refunded';
    case 'VOIDED':
    case 'REVERSED':
      return 'voided';
    case 'FAILED':
    case 'FAILURE':
    case 'REJECTED':
      return 'failed';
    case 'EXPIRED':
    case 'ABANDONED':
      return 'expired';
    case 'CANCELLED':
    case 'CANCELED':
      return 'cancelled';
  }
  return 'pending';
}

function methodOf(data: unknown): Method | null {
  const raw = jsonText(data, '/method');
  if (raw === undefined) return null;
  const method = asciiLower(raw);
  switch (method) {
    case 'card':
      return card;
    case 'wallet':
      return wallet('any');
    case 'bank_installments':
    case 'installments':
      return simpleMethod('bank_installments');
    case 'valu':
      return bnpl('valu');
    case 'bnpl':
      return bnpl('any');
  }
  return otherMethod(method);
}

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/status', '/error/code', '/response/code') ?? '';
  const message = jsonFirstText(body, '/message', '/error/message', '/response/message', '/messages/en') ?? '';
  return [code, message];
}

function amountOf(value: unknown, path: string, currency: string | null): Money | null {
  let cur = 'EGP';
  if (currency !== null) {
    try {
      cur = parseCurrency(currency);
    } catch {
      // keep EGP
    }
  }
  const found = pointer(value, path);
  if (!found.found) return null;
  try {
    return moneyFromJsonMajor(found.value, cur);
  } catch {
    return null;
  }
}

function operationOf(value: string): OperationStatus | undefined {
  switch (asciiUpper(value)) {
    case 'SUCCESS':
      return 'succeeded';
    case 'PENDING':
    case 'REFUND_PENDING':
    case 'INITIATED':
      return 'pending';
    case 'FAILURE':
    case 'FAILED':
    case 'DECLINED':
    case 'ERROR':
    case 'REJECTED':
      return 'failed';
  }
  return undefined;
}

/**
 * The outcome of a refund, void or capture answer: `response.result` when present, else
 * `response.status`, else the top-level `status`.
 */
export function operationStatus(body: unknown): OperationStatus {
  const result = jsonText(body, '/response/result');
  if (result !== undefined) return operationOf(result) ?? 'failed';
  const status = jsonText(body, '/response/status');
  if (status !== undefined) {
    const outcome = operationOf(status);
    if (outcome !== undefined) return outcome;
  }
  const top = jsonText(body, '/status');
  if (top !== undefined) {
    const outcome = operationOf(top);
    if (outcome !== undefined) return outcome;
  }
  return 'failed';
}

const wantsSavedCard = (request: CheckoutRequest) => request.options.save_card === true;

/** The customer reference a saved card lives under: the customer's own id. */
function customerReference(request: CheckoutRequest): string {
  const id = request.customer.id;
  if (id === null || id === '') throw errInvalidRequest("a Kashier saved card needs the customer's id");
  return id;
}

/** A Kashier order status (the reconciliation vocabulary) as a payment status. */
function orderStatusOf(raw: string): Status {
  const upper = asciiUpper(raw);
  switch (upper) {
    case 'CAPTURED':
      return 'paid';
    case 'INITIATED':
    case 'PENDING':
    case 'AUTHENTICATION_INITIATED':
      return 'pending';
  }
  return statusOf(upper);
}

function composite(order: string | null, transaction: string | null): string | null {
  if (order !== null && transaction !== null) return order + ':' + transaction;
  return order;
}

/** The inquiry a transaction record (the transactions API) answers. */
function transactionInquiry(record: unknown, payment: PaymentRef): Inquiry {
  const rawStatus = jsonFirstText(record, '/lastStatus', '/status') ?? 'UNKNOWN';
  let status: Status;
  if (asciiEqualFold(rawStatus, 'Approved')) status = 'paid';
  else if (asciiEqualFold(rawStatus, 'Rejected')) status = 'failed';
  else status = orderStatusOf(rawStatus);
  const inquiry = newInquiry(status, rawStatus);
  inquiry.reference = payment.reference;
  const order = firstText(record, '/id', '/order/orderId');
  inquiry.provider_reference = order;
  inquiry.transaction_id = composite(order, text(record, '/transactionId'));
  const currency = text(record, '/currency');
  for (const path of ['/totalCapturedAmount', '/totalAuthorizedAmount', '/amount']) {
    const m = amountOf(record, path, currency);
    if (m !== null && m.minor > 0n) {
      inquiry.amount = m;
      break;
    }
  }
  const refunded = amountOf(record, '/totalRefundedAmount', currency);
  if (refunded !== null && refunded.minor > 0n) inquiry.refunded = refunded;
  inquiry.method = methodOf(record);
  inquiry.raw = redactedValue(record, []);
  return inquiry;
}

function parseUintBits(s: string, max: number): number | undefined {
  if (!/^[0-9]+$/.test(s)) return undefined;
  const n = BigInt(s);
  return n <= BigInt(max) ? Number(n) : undefined;
}

/**
 * The saved card token names in a Retrieve-tokens answer for customer, with the brand from the
 * payment's transaction record; null when the customer's list doesn't hold it.
 */
export function savedCardOf(body: unknown, token: string, customer: string, record: unknown): CardToken | null {
  const methods = pointer(body, '/response/paymentMethods').value;
  if (!Array.isArray(methods)) return null;
  let saved: unknown;
  let found = false;
  for (const method of methods) {
    const cardToken = jsonText(method, '/card/cardToken');
    if (cardToken === undefined || cardToken !== token) continue;
    const owner = jsonText(method, '/customer/reference');
    if (owner !== undefined && owner !== customer) continue;
    saved = method;
    found = true;
    break;
  }
  if (!found) return null;
  const out = newCardToken(token);
  const number = jsonFirstText(saved, '/card/number') ?? jsonText(record, '/sourceOfFunds/cardInfo/maskedCard') ?? '';
  const digits = number.replace(/[^0-9]/g, '');
  if (digits.length >= 4) out.last_four = digits.slice(-4);
  out.brand = text(record, '/sourceOfFunds/cardInfo/cardBrand');
  const month = jsonText(saved, '/card/expiry/month');
  if (month !== undefined) {
    const n = parseUintBits(month, 255);
    if (n !== undefined) out.expiry_month = n;
  }
  const year = jsonText(saved, '/card/expiry/year');
  if (year !== undefined) {
    const n = parseUintBits(year, 65535);
    if (n !== undefined) out.expiry_year = n < 100 ? n + 2000 : n;
  }
  return out;
}

/**
 * The checkout a pay-with-token answer describes: settled on creation (`CAPTURED`), held
 * (`AUTHORIZED`), waiting for 3-D Secure (`AUTHENTICATION_INITIATED` with a redirect URL), or
 * declined.
 */
function tokenChargeCheckout(config: DriverConfig, request: CheckoutRequest, http: Http, sent: unknown, body: unknown): Checkout {
  const found = pointer(body, '/response');
  const response = found.found ? found.value : null;
  const rawStatus = asciiUpper(jsonText(response, '/status') ?? jsonText(body, '/status') ?? '');
  const order = text(response, '/orderId');
  const redirectUrl = jsonFirstText(response, '/authentication/redirectUrl', '/authentication/redirectURL');
  const awaiting = awaitApproval('saved_card', null);
  let status: Status;
  let action: Action;
  switch (rawStatus) {
    case 'CAPTURED':
    case 'SUCCESS':
      status = 'paid';
      action = awaiting;
      break;
    case 'AUTHORIZED':
      status = 'authorized';
      action = awaiting;
      break;
    case 'AUTHENTICATION_INITIATED':
    case 'PENDING':
    case 'INITIATED':
      if (redirectUrl !== undefined) {
        status = 'requires_action';
        action = redirect(redirectUrl);
      } else {
        status = 'pending';
        action = awaiting;
      }
      break;
    case 'FAILURE':
    case 'FAILED':
    case 'DECLINED':
    case 'REJECTED':
    case 'ERROR':
      // Kashier answered and turned the charge down: nothing was taken.
      throw http.providerError({ status: 402, body, text: encodeJson(body) }, errorFields);
    default:
      // An answer this driver doesn't know: not settled, not refused; reconciliation asks.
      status = 'pending';
      action = awaiting;
  }
  // What settles is what Kashier says it charged, not what was asked.
  let amount = request.amount;
  if (status === 'paid' || status === 'authorized') {
    const m = amountOf(response, '/amount', text(response, '/currency'));
    if (m === null) throw errDecode(config.name, 'the token charge answer has no amount');
    amount = m;
  }
  return {
    provider: config.name,
    reference: request.reference,
    provider_reference: order,
    status,
    action,
    amount,
    raw_request: http.redact(sent),
    raw_response: http.redact(body),
  };
}

const truncate = (s: string, n: number) => Array.from(s).slice(0, n).join('');

function withReference(request: CheckoutRequest): Record<string, unknown> {
  return { ...request.metadata, reference: request.reference };
}

/** The latest representable instant, 9999-12-31T23:59:59Z, in Unix seconds. */
const maxUnix = 253402300799;

/** An RFC 3339 UTC time with the fraction's trailing zeros dropped. */
function rfc3339(ms: number): string {
  return new Date(ms).toISOString().replace(/\.(\d*?)0*Z$/, (_m, f: string) => (f === '' ? 'Z' : `.${f}Z`));
}

async function inquireSession(ctx: Ctx, config: DriverConfig, payment: PaymentRef, session: string): Promise<Inquiry> {
  const hdrs = headers(config);
  const http = new Http(config);
  const response = http.ensure(
    await http.get(ctx, api(config) + '/v3/payment/sessions/' + session + '/payment', hdrs),
    errorFields,
  );
  let body = response.body;
  if (isObject(body) && Object.prototype.hasOwnProperty.call(body, 'data')) body = body.data;
  const rawStatus = jsonText(body, '/status') ?? 'UNKNOWN';
  const inquiry = newInquiry(statusOf(rawStatus), rawStatus);
  inquiry.reference = firstText(body, '/merchantOrderId', '/order') ?? payment.reference;
  inquiry.provider_reference = session;
  // The documented session payment carries Kashier's `orderId` ("NA" until there is one) and no
  // transaction id: a refund then targets the order's pay transaction.
  let order = text(body, '/kashierOrderId') ?? text(body, '/orderId');
  if (order !== null && asciiEqualFold(order, 'NA')) order = null;
  inquiry.transaction_id = composite(order, text(body, '/transactionId'));
  inquiry.amount = amountOf(body, '/amount', text(body, '/currency'));
  inquiry.method = methodOf(body);
  inquiry.raw = http.redact(response.body);
  return inquiry;
}

/**
 * The newest payment transaction Kashier recorded for reference (the transactions API matches
 * the merchant order id partially: only an exact match counts).
 */
async function findTransaction(ctx: Ctx, config: DriverConfig, reference: string): Promise<unknown> {
  const secret = config.secret('secret_key');
  const http = new Http(config);
  const response = http.ensure(
    await http.get(ctx, api(config) + '/v2/aggregator/transactions', [{ name: 'Authorization', value: secret }], [
      { name: 'search', value: reference },
      { name: 'sortType', value: '-1' },
      { name: 'limit', value: '50' },
    ]),
    errorFields,
  );
  let list: unknown;
  if (isObject(response.body)) {
    list = Object.prototype.hasOwnProperty.call(response.body, 'body') ? response.body.body : response.body.data;
  }
  if (!Array.isArray(list)) return undefined;
  for (const record of list) {
    const id = jsonText(record, '/merchantOrderId');
    if (id === undefined || id !== reference) continue;
    const kind = jsonText(record, '/type');
    if (kind !== undefined && !asciiEqualFold(kind, 'PAYMENT')) continue;
    return record;
  }
  return undefined;
}

/** Reads a payment with no session (a saved-card charge) from Kashier's transaction record. */
async function inquireTransaction(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
  const record = await findTransaction(ctx, config, payment.reference);
  if (record === undefined) {
    // Nothing recorded (yet): neither paid nor failed.
    return newInquiry('pending', 'NOT_FOUND', { reference: payment.reference });
  }
  return transactionInquiry(record, payment);
}

/**
 * The card a paid payment saved: the token on Kashier's transaction record, kept only if the
 * customer's saved-card list holds it (so a one-time token never becomes a saved card).
 */
async function savedCard(ctx: Ctx, config: DriverConfig, payment: PaymentRef, customer: string): Promise<CardToken | null> {
  const record = await findTransaction(ctx, config, payment.reference);
  if (record === undefined) return null;
  const token = jsonText(record, '/sourceOfFunds/cardInfo/cardDataToken');
  if (token === undefined) return null;
  const apiKey = config.secret('api_key');
  const merchantId = config.require('merchant_id');
  const http = new Http(config);
  const response = http.ensure(
    await http.get(
      ctx,
      fep(config) + '/v3/cards/customer',
      [{ name: 'Kashier-Hash', value: tokenizationHash(apiKey, merchantId, customer) }],
      [
        { name: 'customerReference', value: customer },
        { name: 'merchantId', value: merchantId },
      ],
    ),
    errorFields,
  );
  return savedCardOf(response.body, token, customer, record);
}

async function operate(
  ctx: Ctx,
  config: DriverConfig,
  payment: PaymentRef,
  body: Record<string, unknown> & { transaction: Record<string, unknown> },
  amount: Money,
): Promise<OperationResult> {
  // A saved-card charge settles on creation with only Kashier's order id.
  let target: string;
  if (payment.transaction_id !== null && payment.transaction_id !== '') target = payment.transaction_id;
  else if (payment.provider_reference !== null && isOrderId(payment.provider_reference)) target = payment.provider_reference;
  else target = requireTransactionId(payment, config.name);
  let order = target;
  const colon = target.indexOf(':');
  if (colon !== -1) {
    body.transaction.targetTransactionId = target.slice(colon + 1);
    order = target.slice(0, colon);
  }
  // No transaction id: Kashier refunds (or voids) the order's pay transaction.
  const secret = config.secret('secret_key');
  const http = new Http(config);
  const response = http.ensure(
    await http.putJson(ctx, fep(config) + '/v3/orders/' + order, [{ name: 'Authorization', value: secret }], body),
    errorFields,
  );
  return {
    status: operationStatus(response.body),
    provider_id: firstText(response.body, '/response/transactionId', '/transactionId'),
    amount,
    raw: http.redact(response.body),
  };
}

/** The Kashier driver. */
export class KashierGateway extends BaseGateway {
  constructor() {
    super('kashier');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key', 'api_key'],
      options: ['merchant_id', 'base_url', 'fep_url', 'save_card_mode', 'token_interaction_source'],
      required: ['secret_key', 'api_key', 'merchant_id'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'void', 'webhook', 'return', 'charge_saved_card'],
      methods: ['card', 'wallet', 'bank_installments', 'bnpl', 'apple_pay', 'meeza', 'instapay'],
      signature_covers_outcome: true,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  /** Creates a payment session and returns its hosted page. */
  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const hdrs = headers(config);
    const merchantId = config.require('merchant_id');
    if (request.return_url === null) throw errInvalidRequest('Kashier needs a return URL (merchantRedirect)');
    let seconds = 3600;
    if (request.expires_in !== null && BigInt(Math.trunc(request.expires_in)) <= 9223372036854775807n) {
      seconds = Math.trunc(request.expires_in);
    }
    const nowMs = now(ctx).getTime();
    const nowUnix = Math.floor(nowMs / 1000);
    if (seconds > maxUnix - nowUnix) throw errInvalidRequest(`the expiry of ${seconds} seconds is out of range`);
    const expireAt = rfc3339(nowMs + seconds * 1000);
    const customer: Record<string, unknown> = {
      email: request.customer.email,
      reference: request.customer.id ?? request.reference,
    };
    const body: Record<string, unknown> = {
      expireAt,
      maxFailureAttempts: 3,
      paymentType: 'credit',
      amount: moneyDecimal(request.amount),
      currency: request.amount.currency,
      order: request.reference,
      merchantId,
      merchantRedirect: request.return_url,
      type: 'one-time',
      display: request.language,
      interactionSource: 'ECOMMERCE',
      customer,
      metaData: withReference(request),
    };
    if (request.webhook_url !== null) body.serverWebhook = request.webhook_url;
    const methods = allowedMethods(request.methods);
    if (methods !== undefined) body.allowedMethods = methods;
    if (request.description !== null) body.description = truncate(request.description, 119);
    if (wantsSavedCard(request)) {
      // Kashier saves the card under the customer reference: it must be the customer's own id,
      // the same one a later charge sends.
      customer.reference = customerReference(request);
      const mode = config.getOr('save_card_mode', 'forced');
      if (mode !== 'forced' && mode !== 'optional') {
        throw errConfig(`Kashier option save_card_mode must be \`forced\` or \`optional\`, not \`${mode}\``);
      }
      body.saveCard = mode;
    }
    const http = new Http(config);
    const response = http.ensure(await http.postJson(ctx, api(config) + '/v3/payment/sessions', hdrs, body), errorFields);
    const session = jsonFirstText(response.body, '/_id', '/data/_id', '/id');
    if (session === undefined) throw errDecode(config.name, 'the session has no _id');
    const link = jsonFirstText(response.body, '/sessionUrl', '/data/sessionUrl');
    if (link === undefined) throw errDecode(config.name, 'the session has no sessionUrl');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: session,
      status: 'pending',
      action: hostedSession(session, link, null, null),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  /**
   * Reads the payment session, or the transaction record of a payment with no session (a
   * saved-card charge); a paid payment that saves a card reads the saved card too.
   */
  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const inquiry =
      payment.provider_reference !== null && !isOrderId(payment.provider_reference)
        ? await inquireSession(ctx, config, payment, payment.provider_reference)
        : // A saved-card charge (or a charge whose answer was lost): no session to ask.
          await inquireTransaction(ctx, config, payment);
    if ((inquiry.status === 'paid' || inquiry.status === 'authorized') && payment.save_card_for !== null) {
      try {
        inquiry.card = await savedCard(ctx, config, payment, payment.save_card_for);
      } catch (error) {
        console.warn('egypay kashier saved card lookup failed', {
          reference: payment.reference,
          error: (error as Error)?.message ?? String(error),
        });
      }
    }
    return inquiry;
  }

  /** Charges a saved card with the pay-with-token API. */
  override async chargeSaved(ctx: Ctx, config: DriverConfig, request: CheckoutRequest, cardToken: CardToken): Promise<Checkout> {
    const apiKey = config.secret('api_key');
    const merchantId = config.require('merchant_id');
    const customer = customerReference(request);
    const token = cardToken.token;
    if (token === '') throw errInvalidRequest('an empty Kashier card token');
    const amount = moneyDecimal(request.amount);
    const currency = request.amount.currency;
    const hash = orderHash(apiKey, merchantId, request.reference, amount, currency, customer);
    const source = config.getOr('token_interaction_source', 'MOTO');
    const reconciliation: Record<string, unknown> = {};
    if (request.webhook_url !== null) reconciliation.webhookUrl = request.webhook_url;
    if (request.return_url !== null) {
      reconciliation.merchantRedirect = request.return_url;
      reconciliation.redirect = true;
    }
    const order: Record<string, unknown> = { reference: request.reference, amount, currency };
    if (request.description !== null) order.description = truncate(request.description, 119);
    const enable3DS = request.options.enable_3ds === true;
    const body: Record<string, unknown> = {
      apiOperation: 'PAY',
      paymentMethod: { type: 'CARD', card: { cardToken: token, enable3DS } },
      order,
      customer: { reference: customer },
      interactionSource: source,
      reconciliation,
      metaData: withReference(request),
      merchantId,
      timestamp: String(now(ctx).getTime()),
    };
    const http = new Http(config);
    const response = http.ensure(
      await http.postJson(ctx, fep(config) + '/v3/orders', [{ name: 'Kashier-Hash', value: hash }], body),
      errorFields,
    );
    return tokenChargeCheckout(config, request, http, body, response.body);
  }

  /** Refunds part or all of the order's pay transaction. */
  override refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    return operate(
      ctx,
      config,
      payment,
      {
        apiOperation: 'REFUND',
        reason: request.reason ?? 'Refund',
        transaction: { amount: new JsonNumber(numberText(new JsonNumber(moneyDecimal(request.amount)))) },
      },
      request.amount,
    );
  }

  /** Voids the order's pay transaction. */
  override void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    return operate(ctx, config, payment, { apiOperation: 'VOID', transaction: {} }, payment.amount);
  }

  /** Verifies and reads an `x-kashier-signature` webhook. */
  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const apiKey = config.secret('api_key');
    const received = request.header(signatureHeader);
    if (received === undefined) throw errMissingSignature(config.name);
    const payload = request.json(config.name);
    if (!isObject(payload) || !Object.prototype.hasOwnProperty.call(payload, 'data')) {
      throw errDecode(config.name, 'the webhook has no `data`');
    }
    const data = payload.data;
    const rawKeys = pointer(data, '/signatureKeys').value;
    if (!Array.isArray(rawKeys) || rawKeys.length === 0) {
      // Without the signed key list nothing can be verified: fail closed.
      throw errMissingSignature(config.name);
    }
    const expected = hmacSha256Hex(apiKey, webhookSignatureString(data));
    if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
    // Everything used to locate or settle the payment must be signed.
    const signed = stringKeys(data);
    for (const key of signedWebhookKeys) {
      if (!signed.includes(key)) throw errMissingSignature(config.name);
    }
    const eventName = asciiLower(jsonText(payload, '/event') ?? 'pay');
    const outcome = asciiUpper(jsonText(data, '/status') ?? '');
    let kind: WebhookKind = 'payment';
    let status: Status;
    const success = outcome === 'SUCCESS';
    if (eventName === 'refund' && success) {
      kind = 'refund';
      status = 'refunded';
    } else if (eventName === 'partial_refund' && success) {
      kind = 'refund';
      status = 'partially_refunded';
    } else if ((eventName === 'void' || eventName === 'reversal') && success) {
      kind = 'void';
      status = 'voided';
    } else if (eventName === 'refund' || eventName === 'partial_refund') {
      // A failed or pending refund/void leaves the payment as it was.
      kind = 'refund';
      status = 'paid';
    } else if (eventName === 'void' || eventName === 'reversal') {
      kind = 'void';
      status = 'paid';
    } else if (eventName === 'reject' && success) {
      // A successful `reject` turns the payment down (an instalment or BNPL application).
      status = 'failed';
    } else if (eventName === 'authorize' && success) {
      status = 'authorized';
    } else if (success) {
      status = 'paid';
    } else if (outcome === 'FAILURE') {
      status = 'failed';
    } else {
      status = statusOf(outcome);
    }
    const transaction = jsonText(data, '/transactionId') ?? '';
    const event = newWebhookEvent(config.name, status, eventName + ':' + outcome, transaction + ':' + eventName + ':' + outcome);
    event.kind = kind;
    event.reference = text(data, '/merchantOrderId');
    event.provider_reference = text(data, '/kashierOrderId');
    if (event.provider_reference !== null) event.transaction_id = event.provider_reference + ':' + transaction;
    event.amount = amountOf(data, '/amount', text(data, '/currency'));
    event.method = methodOf(data);
    event.raw = redactedValue(payload, config.secretValues());
    return event;
  }

  /** Verifies a signed redirect. */
  override async verifyReturn(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const apiKey = config.secret('api_key');
    const fields = request.fields();
    const received = fields.get('signature');
    if (received === undefined) throw errMissingSignature(config.name);
    // Absent is `null`; present but empty stays empty (the docs' sample).
    const message = redirectFields.map((key) => key + '=' + (fields.get(key) ?? 'null')).join('&');
    if (!hexEq(hmacSha256Hex(apiKey, message), received)) throw errInvalidSignature(config.name);
    return {
      reference: fields.get('merchantOrderId') ?? null,
      provider_reference: fields.get('orderId') ?? null,
      verified: true,
    };
  }
}

export const constructors: Record<string, () => Gateway> = {
  kashier: () => new KashierGateway(),
};
