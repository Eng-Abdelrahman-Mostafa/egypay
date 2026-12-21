/**
 * FawryPay: reference codes paid at Fawry outlets (`PayAtFawry`), wallet request-to-pay
 * (`MWALLET`), valU, the hosted checkout for cards and everything else, status v2, refunds,
 * cancelling unpaid references and the V2 server notification.
 *
 * Credentials: `secure_key`. Options: `merchant_code`, `base_url` (the server APIs),
 * `checkout_base_url` (the hosted checkout; defaults to `base_url` when that is set),
 * `charge_path`, `checkout_init_path`.
 *
 * Fawry signs with plain SHA-256 over the concatenated fields followed by the secure key.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  awaitApproval,
  bnpl,
  card,
  currencyFacts,
  customerFullName,
  descriptionOr,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  isObject,
  itemsOrTotal,
  moneyDecimal,
  moneyFromJsonMajor,
  newInquiry,
  newWebhookEvent,
  now,
  numberText,
  optionString,
  otherMethod,
  primaryMethod,
  redactedValue,
  redirect,
  referenceCode,
  simpleMethod,
  text as jsonText,
  wallet,
  type Action,
  type Capabilities,
  type Checkout,
  type CheckoutRequest,
  type ConfigKeys,
  type Ctx,
  type Currency,
  type DriverConfig,
  type Gateway,
  type IncomingRequest,
  type Inquiry,
  type Item,
  type Language,
  type Method,
  type Money,
  type OperationResult,
  type OperationStatus,
  type PaymentRef,
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { hexEq, sha256Hex } from '../signature/index.js';

const base = (config: DriverConfig) => config.baseUrl('https://atfawry.fawrystaging.com', 'https://www.atfawry.com');

/** The hosted checkout's host (production is `https://atfawry.com`, no `www`). */
function checkoutBase(config: DriverConfig): string {
  const u = config.get('checkout_base_url');
  if (u !== undefined) return u.replace(/\/+$/, '');
  return config.baseUrl('https://atfawry.fawrystaging.com', 'https://atfawry.com');
}

const asciiUpper = (s: string) => s.replace(/[a-z]+/g, (m) => m.toUpperCase());
const asciiLower = (s: string) => s.replace(/[A-Z]+/g, (m) => m.toLowerCase());

const sign = (parts: string[], secureKey: string) => sha256Hex(parts.join('') + secureKey);

/** A Fawry order status (any letter case) as a payment status. */
export function statusOf(raw: string): Status {
  switch (asciiUpper(raw)) {
    case 'PAID':
    case 'DELIVERED':
      return 'paid';
    case 'CANCELED':
    case 'CANCELLED':
      return 'cancelled';
    case 'REFUNDED':
      return 'refunded';
    case 'PARTIAL_REFUNDED':
    case 'PARTIALLY_REFUNDED':
      return 'partially_refunded';
    case 'EXPIRED':
      return 'expired';
    case 'FAILED':
      return 'failed';
  }
  return 'pending';
}

/** A decimal amount as Fawry signs it: exactly two digits after the point. */
function twoDP(value: unknown, ok: boolean): string {
  if (!ok) return '';
  try {
    return moneyDecimal(moneyFromJsonMajor(value, 'EGP'));
  } catch {
    return '';
  }
}

function field(payload: unknown, key: string): { found: boolean; value: unknown } {
  if (!isObject(payload) || !Object.prototype.hasOwnProperty.call(payload, key)) {
    return { found: false, value: undefined };
  }
  return { found: true, value: payload[key] };
}

const textOr = (value: unknown, path: string): string => jsonText(value, path) ?? '';
const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

/** The string a V2 server notification is signed over (without the secure key). */
export function notificationString(payload: unknown): string {
  const payment = field(payload, 'paymentAmount');
  const order = field(payload, 'orderAmount');
  return (
    textOr(payload, '/fawryRefNumber') +
    textOr(payload, '/merchantRefNumber') +
    twoDP(payment.value, payment.found) +
    twoDP(order.value, order.found) +
    textOr(payload, '/orderStatus') +
    textOr(payload, '/paymentMethod') +
    textOr(payload, '/paymentRefrenceNumber')
  );
}

function methodOf(raw: string): Method {
  switch (asciiUpper(raw)) {
    case 'PAYATFAWRY':
      return simpleMethod('fawry_reference');
    case 'CARD':
      return card;
    case 'MWALLET':
      return wallet('any');
    case 'VALU':
      return bnpl('valu');
  }
  return otherMethod(asciiLower(asciiUpper(raw)));
}

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/statusCode', '/code') ?? '';
  const message = jsonFirstText(body, '/statusDescription', '/description', '/message') ?? '';
  return [code, message];
}

const language = (l: Language) => (l === 'ar' ? 'ar-eg' : 'en-gb');

function chargeItems(items: Item[]): Record<string, unknown>[] {
  return items.map((item) => ({
    itemId: item.id,
    description: item.description ?? item.name,
    price: moneyDecimal(item.unit_price),
    quantity: item.quantity,
  }));
}

const byId = (a: Item, b: Item) => {
  const l = Buffer.from(a.id, 'utf8');
  const r = Buffer.from(b.id, 'utf8');
  return Buffer.compare(l, r);
};

/**
 * The hosted-checkout signature string (without the secure key): merchant code, reference,
 * customer profile id, return URL, then `itemId + quantity + price` for each item sorted by id.
 */
export function checkoutString(merchantCode: string, reference: string, profile: string, returnUrl: string, items: Item[]): string {
  const sorted = [...items].sort(byId);
  let out = merchantCode + reference + profile + returnUrl;
  for (const item of sorted) out += item.id + String(item.quantity) + moneyDecimal(item.unit_price);
  return out;
}

function credentials(config: DriverConfig): [string, string] {
  const key = config.secret('secure_key');
  const merchant = config.require('merchant_code');
  return [key, merchant];
}

function majorOf(body: unknown, key: string, currency: Currency): Money | null {
  const f = field(body, key);
  if (!f.found) return null;
  try {
    return moneyFromJsonMajor(f.value, currency);
  } catch {
    return null;
  }
}

function fawryReference(payment: PaymentRef, message: string): string {
  if (payment.transaction_id !== null) return payment.transaction_id;
  if (payment.provider_reference !== null) return payment.provider_reference;
  throw errInvalidRequest(message);
}

function succeeded(body: unknown): OperationStatus {
  const code = jsonText(body, '/statusCode');
  return code !== undefined && code !== '200' ? 'failed' : 'succeeded';
}

const I64_MAX = 2n ** 63n - 1n;

/** The payment-id query parameter of a checkout link. */
function paymentIdOf(link: string): string | null {
  const hash = link.indexOf('#');
  const withoutFragment = hash === -1 ? link : link.slice(0, hash);
  const q = withoutFragment.indexOf('?');
  if (q === -1) return null;
  return new URLSearchParams(withoutFragment.slice(q + 1)).get('payment-id');
}

/** The Fawry driver. */
export class FawryGateway extends BaseGateway {
  constructor() {
    super('fawry');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secure_key'],
      options: ['merchant_code', 'base_url', 'checkout_base_url', 'charge_path', 'checkout_init_path'],
      required: ['secure_key', 'merchant_code'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'cancel', 'webhook'],
      methods: ['fawry_reference', 'card', 'wallet', 'bnpl'],
      signature_covers_outcome: true,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  /**
   * Charges a reference code, wallet or valU payment through the server API, or opens the hosted
   * checkout for everything else.
   */
  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const [key, merchant] = credentials(config);
    const profile = request.customer.id ?? '';
    const items = itemsOrTotal(request);
    const http = new Http(config);
    let expiry: bigint | null = null;
    if (request.expires_in !== null) {
      const seconds = request.expires_in <= Number(I64_MAX) ? BigInt(Math.trunc(request.expires_in)) : 0n;
      expiry = BigInt.asIntN(64, BigInt(now(ctx).getTime()) + seconds * 1000n);
    }

    let method = '';
    const primary = primaryMethod(request);
    if (primary !== undefined) {
      if (primary.type === 'fawry_reference') method = 'PAYATFAWRY';
      else if (primary.type === 'wallet') method = 'MWALLET';
      else if (primary.type === 'bnpl' && primary.provider === 'valu') method = 'VALU';
    }

    if (method !== '') {
      const amount = moneyDecimal(request.amount);
      let extra = '';
      if (method === 'MWALLET') {
        const phone = optionString(request, 'wallet_phone');
        if (phone !== undefined) extra = phone;
        else if (request.customer.phone !== '') extra = request.customer.phone;
        else throw errInvalidRequest("a Fawry wallet payment needs the customer's phone");
      } else if (method === 'VALU') {
        const code = optionString(request, 'valu_customer_code');
        if (code === undefined) throw errInvalidRequest('a Fawry valU payment needs the `valu_customer_code` option');
        extra = code;
      }
      const sig = sign([merchant, request.reference, profile, method, amount, extra], key);
      const body: Record<string, unknown> = {
        merchantCode: merchant,
        merchantRefNum: request.reference,
        customerProfileId: profile,
        customerName: customerFullName(request.customer),
        customerMobile: request.customer.phone,
        customerEmail: request.customer.email,
        paymentMethod: method,
        amount,
        currencyCode: request.amount.currency,
        language: language(request.language),
        description: descriptionOr(request, request.reference),
        chargeItems: chargeItems(items),
        signature: sig,
      };
      if (method === 'MWALLET') body.debitMobileWalletNo = extra;
      else if (method === 'VALU') body.valuCustomerCode = extra;
      if (expiry !== null) body.paymentExpiry = expiry;
      if (request.webhook_url !== null) body.orderWebHookUrl = request.webhook_url;
      const path = config.getOr('charge_path', '/ECommerceWeb/Fawry/payments/charge');
      const response = http.ensure(await http.postJson(ctx, base(config) + path, [], body), errorFields);
      const code = jsonText(response.body, '/statusCode');
      if (code !== undefined && code !== '200') throw http.providerError(response, errorFields);
      const referenceNumber = text(response.body, '/referenceNumber');
      let action: Action;
      if (method === 'PAYATFAWRY') {
        if (referenceNumber === null) throw errDecode(config.name, 'the charge has no referenceNumber');
        action = referenceCode(referenceNumber, 'fawry', firstText(response.body, '/expirationTime', '/paymentExpiry'), null);
      } else if (method === 'MWALLET') {
        let qr: string | null = null;
        const t = jsonText(response.body, '/walletQr');
        if (t !== undefined) qr = t.startsWith('data:') ? t : 'data:image/png;base64,' + t;
        action = awaitApproval('wallet', qr);
      } else {
        action = awaitApproval('valu', null);
      }
      return {
        provider: config.name,
        reference: request.reference,
        provider_reference: referenceNumber,
        status: method === 'PAYATFAWRY' ? 'pending' : 'requires_action',
        action,
        amount: request.amount,
        raw_request: http.redact(body),
        raw_response: http.redact(response.body),
      };
    }

    // Hosted checkout: cards, and every method the merchant enabled.
    if (request.return_url === null) throw errInvalidRequest('the Fawry hosted checkout needs a return URL');
    const returnUrl = request.return_url;
    const sig = sha256Hex(checkoutString(merchant, request.reference, profile, returnUrl, items) + key);
    const body: Record<string, unknown> = {
      merchantCode: merchant,
      merchantRefNum: request.reference,
      customerMobile: request.customer.phone,
      customerEmail: request.customer.email,
      customerName: customerFullName(request.customer),
      customerProfileId: profile,
      language: language(request.language),
      chargeItems: chargeItems(items),
      returnUrl,
      authCaptureModePayment: false,
      signature: sig,
    };
    if (primary !== undefined && (primary.type === 'card' || primary.type === 'meeza')) body.paymentMethod = 'CARD';
    if (expiry !== null) body.paymentExpiry = expiry;
    if (request.webhook_url !== null) body.orderWebHookUrl = request.webhook_url;
    const path = config.getOr('checkout_init_path', '/fawrypay-api/api/payments/init');
    const response = http.ensure(await http.postJson(ctx, checkoutBase(config) + path, [], body), errorFields);
    let answer: string;
    const v = response.body;
    if (typeof v === 'string') answer = v.trim().replace(/^"+|"+$/g, '');
    else if (v instanceof JsonNumber) answer = numberText(v);
    else answer = jsonFirstText(v, '/paymentId', '/payment-id', '/url') ?? '';
    if (answer === '') throw errDecode(config.name, 'the checkout init response has no payment id');
    let link: string;
    let paymentId: string | null;
    if (answer.startsWith('http')) {
      link = answer;
      paymentId = paymentIdOf(answer);
    } else {
      link = `${checkoutBase(config)}/atfawry/plugin/?payment-id=${answer}&locale=${request.language}&mode=SEPARATED`;
      paymentId = answer;
    }
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: paymentId,
      status: 'pending',
      action: redirect(link),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  /** Reads the payment with status v2. */
  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const [key, merchant] = credentials(config);
    const sig = sign([merchant, payment.reference], key);
    const http = new Http(config);
    const response = http.ensure(
      await http.get(ctx, base(config) + '/ECommerceWeb/Fawry/payments/status/v2', [], [
        { name: 'merchantCode', value: merchant },
        { name: 'merchantRefNumber', value: payment.reference },
        { name: 'signature', value: sig },
      ]),
      errorFields,
    );
    const body = response.body;
    const rawStatus = jsonText(body, '/orderStatus') ?? 'UNKNOWN';
    const inquiry = newInquiry(statusOf(rawStatus), rawStatus);
    inquiry.reference = text(body, '/merchantRefNumber') ?? payment.reference;
    inquiry.provider_reference = text(body, '/fawryRefNumber');
    inquiry.transaction_id = text(body, '/fawryRefNumber');
    inquiry.amount = majorOf(body, 'orderAmount', payment.amount.currency);
    inquiry.refunded = majorOf(body, 'refundedAmount', payment.amount.currency);
    const m = jsonText(body, '/paymentMethod');
    if (m !== undefined) inquiry.method = methodOf(m);
    inquiry.raw = http.redact(body);
    return inquiry;
  }

  /** Refunds part or all of a paid reference. */
  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const [key, merchant] = credentials(config);
    const referenceNumber = fawryReference(payment, 'a Fawry refund needs the Fawry reference number');
    const amount = moneyDecimal(request.amount);
    const reason = request.reason ?? '';
    const body = {
      merchantCode: merchant,
      referenceNumber,
      refundAmount: amount,
      reason,
      signature: sign([merchant, referenceNumber, amount, reason], key),
    };
    const http = new Http(config);
    const response = http.ensure(
      await http.postJson(ctx, base(config) + '/ECommerceWeb/Fawry/payments/refund', [], body),
      errorFields,
    );
    return { status: succeeded(response.body), provider_id: referenceNumber, amount: request.amount, raw: http.redact(response.body) };
  }

  /** Cancels an unpaid reference. */
  override async cancel(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const [key, merchant] = credentials(config);
    const order = fawryReference(payment, 'cancelling needs the Fawry reference number');
    const lang = 'ar-eg';
    const body = {
      merchantAccount: merchant,
      orderRefNo: order,
      lang,
      signature: sign([merchant, order, lang], key),
    };
    const http = new Http(config);
    const response = http.ensure(
      await http.postJson(ctx, base(config) + '/ECommerceWeb/api/orders/cancel-unpaid-order', [], body),
      errorFields,
    );
    return { status: succeeded(response.body), provider_id: order, amount: payment.amount, raw: http.redact(response.body) };
  }

  /** Verifies and reads a V2 server notification. */
  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const key = config.secret('secure_key');
    const payload = request.json(config.name);
    const received = jsonText(payload, '/messageSignature');
    if (received === undefined) throw errMissingSignature(config.name);
    const expected = sha256Hex(notificationString(payload) + key);
    if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
    const rawStatus = textOr(payload, '/orderStatus');
    const status = statusOf(rawStatus);
    const fawryRef = textOr(payload, '/fawryRefNumber');
    const event = newWebhookEvent(config.name, status, rawStatus, fawryRef + ':' + asciiUpper(rawStatus));
    event.kind = status === 'refunded' || status === 'partially_refunded' ? 'refund' : 'payment';
    event.reference = text(payload, '/merchantRefNumber');
    event.provider_reference = fawryRef === '' ? null : fawryRef;
    event.transaction_id = event.provider_reference;
    event.amount = majorOf(payload, 'orderAmount', 'EGP');
    const m = jsonText(payload, '/paymentMethod');
    if (m !== undefined) event.method = methodOf(m);
    event.raw = redactedValue(payload, config.secretValues());
    return event;
  }

  /** Reads a browser return (Fawry doesn't sign returns). */
  override async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const fields = request.fields();
    return {
      reference: fields.get('merchantRefNumber') ?? fields.get('merchantRefNum') ?? null,
      provider_reference: fields.get('referenceNumber') ?? null,
      verified: false,
    };
  }
}

export const constructors: Record<string, () => Gateway> = {
  fawry: () => new FawryGateway(),
};
