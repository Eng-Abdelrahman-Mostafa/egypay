/**
 * Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
 * signed callbacks.
 *
 * Credentials: `api_password`. Options: `public_key` (the merchant public key), `base_url`
 * (`https://api.merchant.geidea.net`; KSA and UAE have their own hosts), `checkout_url`,
 * `script_url`, `refund_path`.
 *
 * Geidea has no separate sandbox host: test or live is decided by the credentials. The session
 * id is the checkout's provider reference; the order id arrives with the callback and becomes
 * the transaction id (inquiries, refunds and voids need it).
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  bnpl,
  card,
  currencyFacts,
  encodeJson,
  errDecode,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  hostedSession,
  moneyDecimal,
  moneyFromJsonMajor,
  newInquiry,
  newWebhookEvent,
  now,
  numberText,
  otherMethod,
  parseCurrency,
  pointer,
  redactedValue,
  requireTransactionId,
  simpleMethod,
  text as jsonText,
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
  type Header,
  type IncomingRequest,
  type Inquiry,
  type Method,
  type Money,
  type OperationResult,
  type PaymentRef,
  type ProviderResponse,
  type RefundRequest,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { exactEq, hmacSha256Base64 } from '../signature/index.js';

const api = 'https://api.merchant.geidea.net';

const base = (config: DriverConfig) => config.baseUrl(api, api);

/** The timestamp format Geidea's samples send (`2/21/2024 5:16:48 AM`, UTC). */
export function timestamp(ctx: Ctx): string {
  const t = now(ctx);
  const hour = t.getUTCHours();
  const h12 = hour % 12 === 0 ? 12 : hour % 12;
  const two = (n: number) => String(n).padStart(2, '0');
  return (
    `${t.getUTCMonth() + 1}/${t.getUTCDate()}/${t.getUTCFullYear()} ` +
    `${h12}:${two(t.getUTCMinutes())}:${two(t.getUTCSeconds())} ${hour < 12 ? 'AM' : 'PM'}`
  );
}

/** A major-unit amount with exactly two decimals, as Geidea signs it. */
function twoDP(value: unknown): string {
  try {
    return moneyDecimal(moneyFromJsonMajor(value, 'EGP'));
  } catch {
    return valueText(value);
  }
}

/**
 * The session request's signature:
 * `base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))`.
 */
export function sessionSignature(
  apiPassword: string,
  publicKey: string,
  amount: string,
  currency: string,
  reference: string,
  timestamp: string,
): string {
  return hmacSha256Base64(apiPassword, publicKey + amount + currency + reference + timestamp);
}

/** The string a callback is signed over (without the key). */
export function callbackString(publicKey: string, order: unknown, timestamp: string): string {
  const field = (key: string) => {
    const f = pointer(order, '/' + key);
    return f.found ? valueText(f.value) : '';
  };
  const a = pointer(order, '/amount');
  const amount = a.found ? twoDP(a.value) : '';
  return (
    publicKey + amount + field('currency') + field('orderId') + field('status') + field('merchantReferenceId') + timestamp
  );
}

/** An order's `status` / `detailedStatus`, normalised. */
export function statusOf(order: unknown): [Status, string] {
  const status = jsonText(order, '/status') ?? '';
  const detailed = jsonText(order, '/detailedStatus') ?? '';
  const raw = detailed !== '' ? status + '/' + detailed : status;
  let normalised: Status;
  switch (detailed.toLowerCase()) {
    case 'paid':
    case 'captured':
      normalised = status.toLowerCase() === 'success' ? 'paid' : 'pending';
      break;
    case 'authorized':
      normalised = 'authorized';
      break;
    case 'refunded':
      normalised = 'refunded';
      break;
    case 'partiallyrefunded':
    case 'partially_refunded':
      normalised = 'partially_refunded';
      break;
    case 'voided':
    case 'reversed':
      normalised = 'voided';
      break;
    case 'cancelled':
    case 'canceled':
      normalised = 'cancelled';
      break;
    case 'expired':
      normalised = 'expired';
      break;
    case 'failed':
    case 'declined':
    case 'authenticationfailed':
      normalised = 'failed';
      break;
    default:
      normalised = status.toLowerCase() === 'failed' ? 'failed' : 'pending';
  }
  return [normalised, raw];
}

function methodOf(order: unknown): Method | null {
  let kind = jsonFirstText(order, '/paymentMethod/type', '/transactions/0/paymentMethod/type', '/paymentMethod/brand');
  if (kind === undefined) return null;
  kind = kind.toLowerCase();
  switch (kind) {
    case 'card':
    case 'visa':
    case 'mastercard':
      return card;
    case 'meeza':
    case 'meezadigital':
      return simpleMethod('meeza');
    case 'valu':
      return bnpl('valu');
    case 'applepay':
    case 'apple_pay':
      return simpleMethod('apple_pay');
    case 'wallet':
      return wallet('any');
  }
  return otherMethod(kind);
}

function moneyOf(order: unknown): Money | null {
  let currency = 'EGP';
  const code = jsonText(order, '/currency');
  if (code !== undefined) {
    try {
      currency = parseCurrency(code);
    } catch {
      // keep EGP
    }
  }
  const v = pointer(order, '/amount');
  if (!v.found) return null;
  try {
    return moneyFromJsonMajor(v.value, currency);
  } catch {
    return null;
  }
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/detailedResponseCode', '/responseCode') ?? '';
  const message = jsonFirstText(body, '/detailedResponseMessage', '/responseMessage', '/title') ?? '';
  return [code, message];
}

function basic(config: DriverConfig): Header[] {
  const publicKey = config.require('public_key');
  const password = config.secret('api_password');
  const token = Buffer.from(publicKey + ':' + password, 'utf8').toString('base64');
  return [{ name: 'Authorization', value: 'Basic ' + token }];
}

function ensureOk(http: Http, response: ProviderResponse): ProviderResponse {
  http.ensure(response, errorFields);
  const code = jsonText(response.body, '/responseCode');
  if (code !== undefined && code !== '000') throw http.providerError(response, errorFields);
  return response;
}

/** A decimal amount as the JSON number Geidea is sent (parsed as a float: "100.00" is 100.0). */
const amountNumber = (amount: string) => new JsonNumber(numberText(new JsonNumber(amount)));

async function operate(
  ctx: Ctx,
  config: DriverConfig,
  path: string,
  body: Record<string, unknown>,
  amount: Money,
): Promise<OperationResult> {
  const headers = basic(config);
  const http = new Http(config);
  const response = ensureOk(http, await http.postJson(ctx, base(config) + path, headers, body));
  return {
    status: 'succeeded',
    provider_id: jsonFirstText(response.body, '/order/orderId', '/orderId') ?? null,
    amount,
    raw: http.redact(response.body),
  };
}

/** The Geidea driver. */
export class GeideaGateway extends BaseGateway {
  constructor() {
    super('geidea');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['api_password'],
      options: ['public_key', 'base_url', 'checkout_url', 'script_url', 'refund_path'],
      required: ['api_password', 'public_key'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'void', 'cancel', 'webhook', 'return'],
      methods: ['card', 'meeza', 'bnpl', 'bank_installments', 'apple_pay'],
      // `detailedStatus`, which tells paid from authorised or refunded, is not signed.
      signature_covers_outcome: false,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const headers = basic(config);
    const publicKey = config.require('public_key');
    const password = config.secret('api_password');
    const amount = moneyDecimal(request.amount);
    const currency = request.amount.currency;
    const ts = timestamp(ctx);
    const sig = sessionSignature(password, publicKey, amount, currency, request.reference, ts);
    const body: Record<string, unknown> = {
      amount: amountNumber(amount),
      currency,
      timestamp: ts,
      merchantReferenceId: request.reference,
      signature: sig,
      paymentOperation: 'Pay',
      language: request.language,
    };
    if (request.webhook_url !== null) body.callbackUrl = request.webhook_url;
    if (request.return_url !== null) body.returnUrl = request.return_url;
    const customer = request.customer;
    if (customer.email !== '' || customer.phone !== '') {
      body.customer = { email: customer.email, phoneNumber: customer.phone };
    }
    if (Object.keys(request.metadata).length > 0) body.metadata = { custom: encodeJson(request.metadata) };
    const http = new Http(config);
    const response = ensureOk(
      http,
      await http.postJson(ctx, base(config) + '/payment-intent/api/v2/direct/session', headers, body),
    );
    const session = jsonText(response.body, '/session/id');
    if (session === undefined) throw errDecode(config.name, 'the session response has no session.id');
    const checkoutUrl = config.get('checkout_url');
    const url = checkoutUrl !== undefined ? checkoutUrl + session : 'https://www.merchant.geidea.net/hpp/checkout/?' + session;
    const script = config.getOr('script_url', 'https://www.merchant.geidea.net/hpp/geideaCheckout.min.js');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: session,
      status: 'pending',
      action: hostedSession(session, url, script, null),
      amount: request.amount,
      raw_request: http.redact(toValue(body)),
      raw_response: http.redact(response.body),
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const orderId = requireTransactionId(payment, config.name);
    const headers = basic(config);
    const http = new Http(config);
    const response = ensureOk(http, await http.get(ctx, base(config) + '/pgw/api/v1/direct/order/' + orderId, headers));
    const found = pointer(response.body, '/order');
    const order = found.found ? found.value : null;
    const [status, rawStatus] = statusOf(order);
    const inquiry = newInquiry(status, rawStatus);
    inquiry.reference = text(order, '/merchantReferenceId') ?? payment.reference;
    inquiry.provider_reference = payment.provider_reference;
    inquiry.transaction_id = text(order, '/orderId');
    inquiry.amount = moneyOf(order);
    const refunded = pointer(order, '/totalRefundedAmount');
    if (refunded.found) {
      try {
        const m = moneyFromJsonMajor(refunded.value, payment.amount.currency);
        if (m.minor > 0n) inquiry.refunded = m;
      } catch {
        // not an amount
      }
    }
    inquiry.method = methodOf(order);
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const orderId = requireTransactionId(payment, config.name);
    const publicKey = config.require('public_key');
    const password = config.secret('api_password');
    const amount = moneyDecimal(request.amount);
    const ts = timestamp(ctx);
    const sig = hmacSha256Base64(password, ts + publicKey + amount + orderId);
    const body: Record<string, unknown> = {
      orderId,
      refundAmount: amountNumber(amount),
      timestamp: ts,
      signature: sig,
    };
    const path = config.getOr('refund_path', '/pgw/api/v2/direct/refund');
    return operate(ctx, config, path, body, request.amount);
  }

  override async void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const orderId = requireTransactionId(payment, config.name);
    // The documented void request has `orderId` (and an optional `callbackUrl`) only.
    return operate(ctx, config, '/pgw/api/v3/direct/void', { orderId }, payment.amount);
  }

  override async cancel(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    const orderId = requireTransactionId(payment, config.name);
    // `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
    return operate(ctx, config, '/pgw/api/v1/direct/cancel', { orderId, reason: 'CancelledByUser' }, payment.amount);
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const password = config.secret('api_password');
    const publicKey = config.require('public_key');
    const payload = request.json(config.name);
    const received = jsonText(payload, '/signature');
    if (received === undefined) throw errMissingSignature(config.name);
    const found = pointer(payload, '/order');
    if (!found.found) throw errDecode(config.name, 'the callback has no `order`');
    const order = found.value;
    const ts = jsonFirstText(payload, '/timeStamp', '/timestamp') ?? '';
    const expected = hmacSha256Base64(password, callbackString(publicKey, order, ts));
    if (!exactEq(expected, received)) throw errInvalidSignature(config.name);
    const [status, rawStatus] = statusOf(order);
    const orderId = jsonText(order, '/orderId') ?? '';
    const event = newWebhookEvent(config.name, status, rawStatus, orderId + ':' + rawStatus);
    if (status === 'refunded' || status === 'partially_refunded') event.kind = 'refund';
    else if (status === 'voided') event.kind = 'void';
    event.reference = text(order, '/merchantReferenceId');
    event.transaction_id = orderId === '' ? null : orderId;
    event.amount = moneyOf(order);
    if (event.kind === 'refund') {
      const v = pointer(order, '/totalRefundedAmount');
      if (v.found) {
        try {
          const m = moneyFromJsonMajor(v.value, event.amount?.currency ?? 'EGP');
          if (m.minor > 0n) event.amount = m;
        } catch {
          // not an amount
        }
      }
    }
    event.method = methodOf(order);
    event.raw = redactedValue(payload, config.secretValues());
    return event;
  }
}

export const constructors: Record<string, () => Gateway> = {
  geidea: () => new GeideaGateway(),
};
