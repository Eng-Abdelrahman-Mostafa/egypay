/**
 * OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.
 *
 * Credentials: `secret_key` (signs status/refund calls and callbacks). Options: `public_key`,
 * `merchant_id`, `base_url` (`https://sandboxapi.opaycheckout.com` /
 * `https://api.opaycheckout.com`), `refund_path`, `country` (`EG`).
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  bnpl,
  card,
  currencyFacts,
  customerFullName,
  descriptionOr,
  encodeJson,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  isObject,
  itemsOrTotal,
  kiosk,
  newInquiry,
  newWebhookEvent,
  numberText,
  optionString,
  otherMethod,
  parseCurrency,
  pointer,
  primaryMethod,
  redactedValue,
  redirect,
  simpleMethod,
  text as jsonText,
  firstText as jsonFirstText,
  toValue,
  valueText,
  wallet,
  type Capabilities,
  type Checkout,
  type CheckoutRequest,
  type ConfigKeys,
  type Ctx,
  type DriverConfig,
  type Gateway,
  type IncomingRequest,
  type Inquiry,
  type Json,
  type Method,
  type Money,
  type OperationResult,
  type OperationStatus,
  type PaymentRef,
  type ProviderResponse,
  type RefundRequest,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { hexEq, hmacSha3512Hex, hmacSha512Hex } from '../signature/index.js';

const base = (config: DriverConfig) =>
  config.baseUrl('https://sandboxapi.opaycheckout.com', 'https://api.opaycheckout.com');

const country = (config: DriverConfig) => config.getOr('country', 'EG');

function refundedFlag(payload: unknown): boolean {
  const v = pointer(payload, '/refunded').value;
  if (typeof v === 'boolean') return v;
  if (typeof v === 'string') return v === 'true' || v === 't';
  return false;
}

/** The string a callback is signed over. */
export function callbackString(payload: unknown): string {
  const field = (key: string) => {
    const f = pointer(payload, '/' + key);
    return f.found ? valueText(f.value) : '';
  };
  const refunded = refundedFlag(payload) ? 't' : 'f';
  return (
    `{Amount:"${field('amount')}",Currency:"${field('currency')}",Reference:"${field('reference')}",` +
    `Refunded:${refunded},Status:"${field('status')}",Timestamp:"${field('timestamp')}",` +
    `Token:"${field('token')}",TransactionID:"${field('transactionId')}"}`
  );
}

/** An OPay status, normalised. */
export function statusOf(raw: string): Status {
  switch (raw.toUpperCase()) {
    case 'SUCCESS':
      return 'paid';
    case 'FAIL':
    case 'FAILED':
      return 'failed';
    case 'CLOSE':
    case 'CLOSED':
      return 'expired';
    case 'CANCEL':
    case 'CANCELLED':
      return 'cancelled';
  }
  return 'pending';
}

function payMethod(method: Method): string | undefined {
  switch (method.type) {
    case 'card':
    case 'meeza':
      return 'BankCard';
    case 'fawry_reference':
    case 'kiosk':
      return 'ReferenceCode';
    case 'bnpl':
      if (method.provider === 'valu') return 'VALU';
      if (method.provider === 'shahry') return 'Shahry';
      return undefined;
    case 'wallet':
      return method.provider === 'vodafone_cash' ? 'VodafoneCash' : 'MWALLET';
    case 'bank_installments':
      return 'BankInstallment';
  }
  return undefined;
}

function methodOf(instrument: string): Method {
  switch (instrument.toUpperCase()) {
    case 'BANKCARD':
    case 'CARD':
      return card;
    case 'REFERENCECODE':
      return kiosk('any');
    case 'VALU':
      return bnpl('valu');
    case 'SHAHRY':
      return bnpl('shahry');
    case 'VODAFONECASH':
      return wallet('vodafone_cash');
    case 'MWALLET':
    case 'BALANCEPAYMENT':
      return wallet('any');
    case 'BANKINSTALLMENT':
      return simpleMethod('bank_installments');
  }
  return otherMethod(instrument.toUpperCase().toLowerCase());
}

function errorFields(body: unknown): [string, string] {
  return [jsonFirstText(body, '/code') ?? '', jsonFirstText(body, '/message') ?? ''];
}

function ensureOk(http: Http, response: ProviderResponse): ProviderResponse {
  http.ensure(response, errorFields);
  const code = jsonText(response.body, '/code');
  if (code !== undefined && code !== '00000') throw http.providerError(response, errorFields);
  return response;
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;

/** A base-10 signed 64-bit integer (Go's strconv.ParseInt). */
function parseI64(s: string): bigint | undefined {
  if (!/^[+-]?[0-9]+$/.test(s)) return undefined;
  const n = BigInt(s);
  if (n > 2n ** 63n - 1n || n < -(2n ** 63n)) return undefined;
  return n;
}

function amountOf(value: unknown): Money | null {
  const v = pointer(value, '/total');
  if (!v.found) return null;
  let total: bigint | undefined;
  if (v.value instanceof JsonNumber) total = parseI64(v.value.text);
  else if (typeof v.value === 'string') total = parseI64(v.value);
  if (total === undefined) return null;
  let currency = 'EGP';
  const code = jsonText(value, '/currency');
  if (code !== undefined) {
    try {
      currency = parseCurrency(code);
    } catch {
      // keep EGP
    }
  }
  return { minor: total, currency };
}

/**
 * Value with every object's keys in alphabetical order, at every depth, and numbers written the
 * way the reference implementation prints them. OPay signs the request JSON "sorted according
 * to the alphabetical order of the request keys".
 */
export function sorted(value: unknown): Json {
  return normalised(toValue(value));
}

function normalised(value: Json): Json {
  if (value instanceof JsonNumber) return new JsonNumber(numberText(value));
  if (Array.isArray(value)) return value.map(normalised);
  if (isObject(value)) {
    const out: { [key: string]: Json } = {};
    for (const [k, v] of Object.entries(value)) out[k] = normalised(v);
    return out;
  }
  return value;
}

/** The compact JSON text of {@link sorted}: the exact text OPay signs. */
export function sortedJson(value: unknown): string {
  return encodeJson(sorted(value));
}

async function signedPost(
  ctx: Ctx,
  config: DriverConfig,
  path: string,
  body: Record<string, unknown>,
  readOnly: boolean,
): Promise<[Http, ProviderResponse]> {
  const secret = config.secret('secret_key');
  const merchant = config.require('merchant_id');
  const raw = sortedJson(body);
  const sig = hmacSha512Hex(secret, raw);
  const http = new Http(config);
  const response = await http.postRawJson(
    ctx,
    base(config) + path,
    [
      { name: 'Authorization', value: 'Bearer ' + sig },
      { name: 'MerchantId', value: merchant },
    ],
    raw,
    readOnly,
  );
  return [http, response];
}

/** The OPay driver. */
export class OpayGateway extends BaseGateway {
  constructor() {
    super('opay');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key'],
      options: ['public_key', 'merchant_id', 'base_url', 'refund_path', 'country'],
      required: ['secret_key', 'public_key', 'merchant_id'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'webhook'],
      methods: ['card', 'wallet', 'kiosk', 'bnpl', 'bank_installments'],
      signature_covers_outcome: true,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const publicKey = config.require('public_key');
    const merchant = config.require('merchant_id');
    if (request.return_url === null) throw errInvalidRequest('OPay needs a return URL');
    const returnUrl = request.return_url;
    if (request.webhook_url === null) throw errInvalidRequest('OPay needs a callback (webhook) URL');
    const webhookUrl = request.webhook_url;
    const items = itemsOrTotal(request);
    let name = request.reference;
    if (request.description !== null) name = request.description;
    else if (items.length > 0) name = items[0].name;
    const cancelUrl = optionString(request, 'cancel_url') ?? returnUrl;
    let expireAt = 30;
    if (request.expires_in !== null) expireAt = Math.max(Math.floor((request.expires_in + 59) / 60), 1);
    const products = items.map((item) => ({
      productId: item.id,
      name: item.name,
      description: item.description ?? item.name,
      price: item.unit_price.minor,
      quantity: item.quantity,
    }));
    const body: Record<string, unknown> = {
      country: country(config),
      reference: request.reference,
      amount: { total: request.amount.minor, currency: request.amount.currency },
      returnUrl,
      callbackUrl: webhookUrl,
      cancelUrl,
      expireAt,
      product: { name, description: descriptionOr(request, name) },
      productList: products,
      userInfo: {
        userEmail: request.customer.email,
        userId: request.customer.id ?? '',
        userMobile: request.customer.phone,
        userName: customerFullName(request.customer),
      },
    };
    const method = primaryMethod(request);
    if (method !== undefined) {
      const pm = payMethod(method);
      if (pm !== undefined) body.payMethod = pm;
    }
    const http = new Http(config);
    const response = ensureOk(
      http,
      await http.postJson(
        ctx,
        base(config) + '/api/v1/international/cashier/create',
        [
          { name: 'Authorization', value: 'Bearer ' + publicKey },
          { name: 'MerchantId', value: merchant },
        ],
        body,
      ),
    );
    const url = jsonText(response.body, '/data/cashierUrl');
    if (url === undefined) throw errDecode(config.name, 'the cashier response has no cashierUrl');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: text(response.body, '/data/orderNo'),
      status: 'pending',
      action: redirect(url),
      amount: request.amount,
      raw_request: http.redact(toValue(body)),
      raw_response: http.redact(response.body),
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const body = { country: country(config), reference: payment.reference };
    const [http, raw] = await signedPost(ctx, config, '/api/v1/international/cashier/status', body, true);
    const response = ensureOk(http, raw);
    const data = pointer(response.body, '/data').value;
    const rawStatus = jsonText(data, '/status') ?? 'UNKNOWN';
    const inquiry = newInquiry(statusOf(rawStatus), rawStatus);
    inquiry.reference = text(data, '/reference') ?? payment.reference;
    inquiry.provider_reference = text(data, '/orderNo');
    inquiry.transaction_id = text(data, '/orderNo');
    const amount = pointer(data, '/amount');
    if (amount.found) inquiry.amount = amountOf(amount.value);
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const body: Record<string, unknown> = {
      country: country(config),
      reference: request.refund_reference,
      originalReference: payment.reference,
      // The documented request has one amount, the refund's: OPay answers with it as
      // `refundAmount`.
      amount: { total: request.amount.minor, currency: request.amount.currency },
    };
    if (request.reason !== null) body.refundReason = request.reason;
    const path = config.getOr('refund_path', '/api/v1/international/payment/refund/create');
    const [http, raw] = await signedPost(ctx, config, path, body, false);
    const response = ensureOk(http, raw);
    const orderStatus = jsonText(response.body, '/data/orderStatus') ?? '';
    let status: OperationStatus = 'pending';
    switch (orderStatus.toUpperCase()) {
      case 'SUCCESS':
        status = 'succeeded';
        break;
      case 'FAIL':
      case 'FAILED':
      case 'CLOSE':
        status = 'failed';
        break;
    }
    return {
      status,
      provider_id: text(response.body, '/data/orderNo'),
      amount: request.amount,
      raw: http.redact(response.body),
    };
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const secret = config.secret('secret_key');
    const body = request.json(config.name);
    const received = jsonText(body, '/sha512');
    if (received === undefined) throw errMissingSignature(config.name);
    const found = pointer(body, '/payload');
    if (!found.found) throw errDecode(config.name, 'the callback has no `payload`');
    const payload = found.value;
    const expected = hmacSha3512Hex(secret, callbackString(payload));
    if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
    const rawStatus = jsonText(payload, '/status') ?? '';
    // `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly as
    // callbackString signs it.
    const refunded = refundedFlag(payload);
    let status = statusOf(rawStatus);
    if (refunded && rawStatus.toLowerCase() === 'success') status = 'refunded';
    const transaction = jsonText(payload, '/transactionId') ?? '';
    const event = newWebhookEvent(config.name, status, rawStatus, `${transaction}:${rawStatus}:${refunded ? 'refund' : 'pay'}`);
    if (refunded) event.kind = 'refund';
    event.reference = text(payload, '/reference');
    event.transaction_id = transaction === '' ? null : transaction;
    let currency = 'EGP';
    const code = jsonText(payload, '/currency');
    if (code !== undefined) {
      try {
        currency = parseCurrency(code);
      } catch {
        // keep EGP
      }
    }
    const amount = jsonText(payload, '/amount');
    if (amount !== undefined) {
      const minor = parseI64(amount);
      if (minor !== undefined) event.amount = { minor, currency };
    }
    const instrument = jsonText(payload, '/instrumentType');
    if (instrument !== undefined) event.method = methodOf(instrument);
    event.raw = redactedValue(body, config.secretValues());
    return event;
  }
}

export const constructors: Record<string, () => Gateway> = {
  opay: () => new OpayGateway(),
};
