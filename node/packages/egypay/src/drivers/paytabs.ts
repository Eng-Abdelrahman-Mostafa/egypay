/**
 * PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
 * through follow-up transactions, signed IPNs and signed returns.
 *
 * Credentials: `server_key`. Options: `profile_id`, `base_url` (other regions have their own
 * hosts). PayTabs has no separate sandbox host: test profiles are created in the dashboard.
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
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  isObject,
  kiosk,
  moneyDecimal,
  moneyFromJsonMajor,
  newInquiry,
  newWebhookEvent,
  numberText,
  optionString,
  otherMethod,
  parseCurrency,
  redactedValue,
  redirect,
  simpleMethod,
  sortedKeys,
  text as jsonText,
  wallet,
  type Capabilities,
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
import { hexEq, hmacSha256Hex, phpUrlEncode } from '../signature/index.js';

/** The IPN signature header. */
export const signatureHeader = 'signature';

const host = 'https://secure-egypt.paytabs.com';

const base = (config: DriverConfig) => config.baseUrl(host, host);

/**
 * The string a return POST is signed over: every non-empty field but `signature`, sorted by key,
 * encoded like PHP's `http_build_query`.
 */
export function returnString(fields: Map<string, string> | Record<string, string>): string {
  const get = (k: string) => (fields instanceof Map ? fields.get(k) : fields[k]) ?? '';
  const parts: string[] = [];
  for (const key of sortedKeys(fields)) {
    const value = get(key);
    if (key === 'signature' || value === '') continue;
    parts.push(phpUrlEncode(key) + '=' + phpUrlEncode(value));
  }
  return parts.join('&');
}

/** A `payment_result.response_status` for a transaction type, normalised. */
export function statusOf(responseStatus: string, tranType: string): Status {
  const kind = tranType.toLowerCase();
  switch (responseStatus.toUpperCase()) {
    case 'A':
      switch (kind) {
        case 'refund':
          return 'refunded';
        case 'void':
        case 'release':
          return 'voided';
        case 'auth':
          return 'authorized';
        case 'register':
          // A `register` only saves the card: never a payment.
          return 'pending';
      }
      return 'paid';
    case 'H':
    case 'P':
      return 'pending';
    case 'V':
      return 'voided';
    case 'X':
      return 'expired';
    case 'C':
      return 'cancelled';
  }
  return 'failed';
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const textOr = (value: unknown, path: string, fallback: string): string => jsonText(value, path) ?? fallback;

function methodOf(info: unknown): Method | null {
  const raw = jsonFirstText(info, '/payment_method', '/card_scheme');
  if (raw === undefined) return null;
  const method = raw.toLowerCase();
  if (method.includes('meeza')) return simpleMethod('meeza');
  if (method.includes('valu')) return bnpl('valu');
  if (method.includes('aman')) return kiosk('aman');
  if (method.includes('apple')) return simpleMethod('apple_pay');
  if (method.includes('wallet')) return wallet('any');
  if (['visa', 'mastercard', 'card', 'mada', 'amex'].some((p) => method.includes(p))) return card;
  return otherMethod(method);
}

function paymentMethods(methods: Method[]): string[] {
  const out: string[] = [];
  for (const method of methods) {
    switch (method.type) {
      case 'card':
        out.push('creditcard');
        break;
      case 'meeza':
        out.push('meezaqr');
        break;
      case 'bnpl':
        out.push('valu');
        break;
      case 'kiosk':
        out.push('aman');
        break;
      case 'apple_pay':
        out.push('applepay');
        break;
      case 'other':
        out.push(method.value ?? '');
        break;
    }
  }
  return out;
}

function field(body: unknown, key: string): { found: boolean; value: unknown } {
  if (!isObject(body) || !Object.prototype.hasOwnProperty.call(body, key)) return { found: false, value: undefined };
  return { found: true, value: body[key] };
}

function moneyOf(body: unknown): Money | null {
  let currency = 'EGP';
  const code = jsonFirstText(body, '/cart_currency', '/tran_currency');
  if (code !== undefined) {
    try {
      currency = parseCurrency(code);
    } catch {
      // keep EGP
    }
  }
  let value = field(body, 'cart_amount');
  if (!value.found) {
    value = field(body, 'tran_total');
    if (!value.found) return null;
  }
  try {
    return moneyFromJsonMajor(value.value, currency);
  } catch {
    return null;
  }
}

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/code', '/payment_result/response_code') ?? '';
  const message = jsonFirstText(body, '/message', '/payment_result/response_message') ?? '';
  return [code, message];
}

function auth(config: DriverConfig): Header[] {
  return [{ name: 'Authorization', value: config.secret('server_key') }];
}

function profile(config: DriverConfig): JsonNumber | string {
  const id = config.require('profile_id');
  if (/^[+-]?\d+$/.test(id)) {
    const n = BigInt(id);
    if (n >= -(2n ** 63n) && n <= 2n ** 63n - 1n) return new JsonNumber(n.toString());
  }
  return id;
}

const decimalNumber = (amount: Money) => new JsonNumber(numberText(new JsonNumber(moneyDecimal(amount))));

async function followUp(
  ctx: Ctx,
  config: DriverConfig,
  payment: PaymentRef,
  tranType: string,
  amount: Money,
  reason: string | null,
  cartId: string,
): Promise<OperationResult> {
  const tranRef = payment.transaction_id ?? payment.provider_reference;
  if (tranRef === null) throw errInvalidRequest(`a PayTabs ${tranType} needs the original tran_ref`);
  const profileId = profile(config);
  const body: Record<string, unknown> = {
    profile_id: profileId,
    tran_type: tranType,
    tran_class: 'ecom',
    cart_id: cartId,
    cart_currency: amount.currency,
    cart_amount: decimalNumber(amount),
    cart_description: reason ?? tranType,
    tran_ref: tranRef,
  };
  const headers = auth(config);
  const http = new Http(config);
  const response = http.ensure(await http.postJson(ctx, base(config) + '/payment/request', headers, body), errorFields);
  let status: OperationStatus = 'failed';
  switch (textOr(response.body, '/payment_result/response_status', '')) {
    case 'A':
      status = 'succeeded';
      break;
    case 'H':
    case 'P':
      status = 'pending';
      break;
  }
  return { status, provider_id: text(response.body, '/tran_ref'), amount, raw: http.redact(response.body) };
}

/** PayTabs. */
export class PaytabsGateway extends BaseGateway {
  constructor() {
    super('paytabs');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['server_key'],
      options: ['profile_id', 'base_url'],
      required: ['server_key', 'profile_id'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'void', 'capture', 'webhook', 'return'],
      methods: ['card', 'meeza', 'bnpl', 'kiosk', 'apple_pay'],
      signature_covers_outcome: true,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const headers = auth(config);
    const profileId = profile(config);
    const tranType = optionString(request, 'capture') === 'manual' ? 'auth' : 'sale';
    const customer = request.customer;
    const body: Record<string, unknown> = {
      profile_id: profileId,
      tran_type: tranType,
      tran_class: 'ecom',
      cart_id: request.reference,
      cart_description: descriptionOr(request, request.reference),
      cart_currency: request.amount.currency,
      cart_amount: decimalNumber(request.amount),
      paypage_lang: request.language,
      hide_shipping: true,
      customer_details: {
        name: customerFullName(customer),
        email: customer.email,
        phone: customer.phone,
        street1: customer.street ?? 'NA',
        city: customer.city ?? 'Cairo',
        state: 'C',
        country: customer.country ?? 'EG',
      },
    };
    if (request.webhook_url !== null) body.callback = request.webhook_url;
    if (request.return_url !== null) body.return = request.return_url;
    const methods = paymentMethods(request.methods);
    if (methods.length > 0) body.payment_methods = methods;
    const http = new Http(config);
    const response = http.ensure(await http.postJson(ctx, base(config) + '/payment/request', headers, body), errorFields);
    const url = jsonText(response.body, '/redirect_url');
    if (url === undefined) throw errDecode(config.name, 'the response has no redirect_url');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: text(response.body, '/tran_ref'),
      status: 'pending',
      action: redirect(url),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const profileId = profile(config);
    const body: Record<string, unknown> = { profile_id: profileId };
    if (payment.provider_reference !== null) body.tran_ref = payment.provider_reference;
    else body.cart_id = payment.reference;
    const headers = auth(config);
    const http = new Http(config);
    const response = http.ensure(
      await http.postJsonReadOnly(ctx, base(config) + '/payment/query', headers, body),
      errorFields,
    );
    // A cart_id query answers with a list; take the latest transaction.
    let transaction: unknown = response.body;
    if (Array.isArray(transaction)) transaction = transaction.length > 0 ? transaction[transaction.length - 1] : null;
    const responseStatus = textOr(transaction, '/payment_result/response_status', '');
    const tranType = textOr(transaction, '/tran_type', 'sale');
    const status: Status = responseStatus !== '' ? statusOf(responseStatus, tranType) : 'pending';
    const inquiry = newInquiry(status, tranType + ':' + responseStatus);
    inquiry.reference = text(transaction, '/cart_id') ?? payment.reference;
    inquiry.provider_reference = text(transaction, '/tran_ref');
    inquiry.transaction_id = text(transaction, '/tran_ref');
    inquiry.amount = moneyOf(transaction);
    const info = field(transaction, 'payment_info');
    if (info.found) inquiry.method = methodOf(info.value);
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  override refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    return followUp(ctx, config, payment, 'refund', request.amount, request.reason, request.refund_reference);
  }

  override void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    return followUp(ctx, config, payment, 'void', payment.amount, null, payment.reference);
  }

  override capture(ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money): Promise<OperationResult> {
    return followUp(ctx, config, payment, 'capture', amount, null, payment.reference);
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const key = config.secret('server_key');
    const received = request.header(signatureHeader);
    if (received === undefined) throw errMissingSignature(config.name);
    if (!hexEq(hmacSha256Hex(key, request.body), received)) throw errInvalidSignature(config.name);
    const body = request.json(config.name);
    // PayTabs' SDK checks that the IPN belongs to the configured profile before trusting it.
    const expected = config.get('profile_id');
    if (expected !== undefined) {
      const got = jsonText(body, '/profile_id');
      if (got !== undefined && expected.trim() !== got.trim()) throw errInvalidSignature(config.name);
    }
    const responseStatus = textOr(body, '/payment_result/response_status', '');
    const tranType = textOr(body, '/tran_type', 'sale');
    let status = statusOf(responseStatus, tranType);
    const tranRef = textOr(body, '/tran_ref', '');
    const succeeded = responseStatus.toUpperCase() === 'A';
    let kind: WebhookKind = 'payment';
    // A declined refund or void says nothing new about the payment.
    switch (tranType.toLowerCase()) {
      case 'refund':
        kind = 'refund';
        if (!succeeded) status = 'paid';
        break;
      case 'void':
      case 'release':
        kind = 'void';
        if (!succeeded) status = 'paid';
        break;
    }
    const event = newWebhookEvent(config.name, status, tranType + ':' + responseStatus, tranRef + ':' + responseStatus);
    event.kind = kind;
    event.reference = text(body, '/cart_id');
    const previous = text(body, '/previous_tran_ref');
    event.provider_reference = previous !== null && kind !== 'payment' ? previous : tranRef;
    event.transaction_id = tranRef;
    event.amount = moneyOf(body);
    const info = field(body, 'payment_info');
    if (info.found) event.method = methodOf(info.value);
    event.raw = redactedValue(body, config.secretValues());
    return event;
  }

  override async verifyReturn(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const key = config.secret('server_key');
    const fields = request.fields();
    const received = fields.get('signature');
    if (received === undefined) throw errMissingSignature(config.name);
    if (!hexEq(hmacSha256Hex(key, returnString(fields)), received)) throw errInvalidSignature(config.name);
    return {
      verified: true,
      reference: fields.get('cartId') ?? null,
      provider_reference: fields.get('tranRef') ?? null,
    };
  }
}

export const constructors: Record<string, () => Gateway> = {
  paytabs: () => new PaytabsGateway(),
};
