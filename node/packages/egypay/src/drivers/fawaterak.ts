/**
 * Fawaterak: `invoiceInitPay` (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup and
 * `hashKey` webhooks.
 *
 * Credentials: `api_key` (also the "vendor key" webhooks are signed with). Options: `base_url`,
 * `method_ids` (which Fawaterak `payment_method_id` serves each method).
 *
 * The webhook `hashKey` covers the invoice id, key and payment method but not the status or the
 * amount, so the webhook pipeline settles only from `getInvoiceData`. Fawaterak has no public
 * refund or void API.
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
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  firstNameOrNA,
  firstText as jsonFirstText,
  isObject,
  itemsOrTotal,
  kiosk,
  lastNameOrNA,
  methodString,
  moneyDecimal,
  moneyFromJsonMajor,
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
  referenceCode,
  requireProviderReference,
  simpleMethod,
  text as jsonText,
  toValue,
  wallet,
  type Action,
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
  type Json,
  type Method,
  type PaymentRef,
  type ProviderResponse,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { hexEq, hmacSha256Hex } from '../signature/index.js';

const defaultMethodIds = 'card=2,fawry=3,meeza=4,wallet=4';

const base = (config: DriverConfig) => config.baseUrl('https://staging.fawaterk.com', 'https://app.fawaterk.com');

/** The string a paid webhook's `hashKey` is computed over. */
export function paidHashString(invoiceId: string, invoiceKey: string, paymentMethod: string): string {
  return 'InvoiceId=' + invoiceId + '&InvoiceKey=' + invoiceKey + '&PaymentMethod=' + paymentMethod;
}

/** The string a cancellation/expiry webhook's `hashKey` is computed over. */
export function expiryHashString(referenceId: string, paymentMethod: string): string {
  return 'referenceId=' + referenceId + '&PaymentMethod=' + paymentMethod;
}

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);

/** An id as a JSON integer when it is one, else as a string. */
function idValue(id: string): JsonNumber | string {
  if (/^[+-]?\d+$/.test(id)) {
    const n = BigInt(id);
    if (n >= I64_MIN && n <= I64_MAX) return new JsonNumber(id);
  }
  return id;
}

/** The Fawaterak `payment_method_id` for a method; invalid_request when `method_ids` has none. */
export function methodId(config: DriverConfig, method: Method): JsonNumber | string {
  if (method.type === 'other') return idValue(method.value ?? '');
  let key: string;
  switch (method.type) {
    case 'card':
      key = 'card';
      break;
    case 'fawry_reference':
      key = 'fawry';
      break;
    case 'meeza':
      key = 'meeza';
      break;
    case 'wallet':
      key = 'wallet';
      break;
    case 'kiosk':
      key = method.network === 'aman' ? 'aman' : method.network === 'masary' ? 'masary' : 'kiosk';
      break;
    case 'bnpl':
      key = 'valu';
      break;
    case 'bank_installments':
      key = 'installments';
      break;
    default:
      // apple_pay, instapay, paypal, google_pay and link share their kind's name.
      key = method.type;
  }
  for (const entry of config.getOr('method_ids', defaultMethodIds).split(',')) {
    const eq = entry.indexOf('=');
    if (eq === -1) continue;
    if (entry.slice(0, eq).trim().toLowerCase() === key.toLowerCase()) return idValue(entry.slice(eq + 1).trim());
  }
  throw errInvalidRequest(
    `no Fawaterak payment_method_id is configured for ${methodString(method)} (set \`${key}=<id>\` in method_ids)`,
  );
}

function errorFields(body: unknown): [string, string] {
  let message = jsonFirstText(body, '/message', '/data/message');
  if (message === undefined) {
    message = '';
    const found = pointer(body, '/message');
    if (found.found) message = encodeJson(found.value);
  }
  const code = jsonFirstText(body, '/status') ?? '';
  return [code, message];
}

function ensureOk(http: Http, response: ProviderResponse): ProviderResponse {
  response = http.ensure(response, errorFields);
  const status = jsonText(response.body, '/status');
  if (status !== undefined && status !== 'success') throw http.providerError(response, errorFields);
  return response;
}

function bearer(config: DriverConfig): Header[] {
  return [{ name: 'Authorization', value: 'Bearer ' + config.secret('api_key') }];
}

function methodOf(name: string): Method {
  const lower = name.toLowerCase();
  if (lower.includes('fawry')) return simpleMethod('fawry_reference');
  if (lower.includes('meeza')) return simpleMethod('meeza');
  if (lower.includes('aman')) return kiosk('aman');
  if (lower.includes('masary')) return kiosk('masary');
  if (lower.includes('wallet') || lower.includes('vodafone')) return wallet('any');
  if (lower.includes('card') || lower.includes('visa') || lower.includes('master')) return card;
  if (lower.includes('valu')) return bnpl('valu');
  return otherMethod(lower);
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;

/** Fawaterak. */
export class FawaterakGateway extends BaseGateway {
  constructor() {
    super('fawaterak');
  }

  configKeys(): ConfigKeys {
    return { secrets: ['api_key'], options: ['base_url', 'method_ids'], required: ['api_key'] };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'webhook'],
      methods: ['card', 'wallet', 'fawry_reference', 'meeza', 'kiosk', 'bnpl'],
      signature_covers_outcome: false,
      signed_timestamp: false,
      partial_refunds: false,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const headers = bearer(config);
    const method = primaryMethod(request) ?? card;
    const paymentMethodId = methodId(config, method);
    const customer = request.customer;
    // The total is sent as the JSON number the decimal parses to ("100.00" is written 100.0).
    const cartTotal = new JsonNumber(numberText(new JsonNumber(moneyDecimal(request.amount))));
    const redirection: Record<string, unknown> = {};
    if (request.return_url !== null) {
      for (const key of ['successUrl', 'failUrl', 'pendingUrl']) redirection[key] = request.return_url;
    }
    if (request.webhook_url !== null) redirection.webhookUrl = request.webhook_url;
    const cartItems = itemsOrTotal(request).map((item) => ({
      name: item.name,
      price: moneyDecimal(item.unit_price),
      quantity: String(item.quantity),
    }));
    const body: Record<string, unknown> = {
      payment_method_id: paymentMethodId,
      cartTotal,
      currency: request.amount.currency,
      customer: {
        first_name: firstNameOrNA(customer),
        last_name: lastNameOrNA(customer),
        email: customer.email,
        phone: customer.phone,
        address: customer.street ?? 'NA',
      },
      redirectionUrls: redirection,
      cartItems,
      payLoad: { reference: request.reference },
    };
    if (method.type === 'wallet') body.mobileWalletNumber = optionString(request, 'wallet_phone') ?? customer.phone;
    const http = new Http(config);
    const response = ensureOk(http, await http.postJson(ctx, base(config) + '/api/v2/invoiceInitPay', headers, body));
    const data = pointer(response.body, '/data').value;
    const invoice = jsonText(data, '/invoice_id');
    if (invoice === undefined) throw errDecode(config.name, 'the response has no invoice_id');
    const payment = pointer(data, '/payment_data').value;
    const code = (path: string, network: string, qr: string): Action | undefined => {
      const c = jsonText(payment, path);
      if (c === undefined) return undefined;
      const qrCode = qr !== '' ? text(payment, qr) : null;
      return referenceCode(c, network, text(payment, '/expireDate'), qrCode);
    };
    let action: Action | undefined;
    const url = jsonText(payment, '/redirectTo');
    if (url !== undefined) action = redirect(url);
    else
      action =
        code('/fawryCode', 'fawry', '') ??
        code('/meezaReference', 'meeza', '/meezaQrCode') ??
        code('/amanCode', 'aman', '') ??
        code('/masaryCode', 'masary', '');
    if (action === undefined) throw errDecode(config.name, 'payment_data has no redirect URL or payment code');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: invoice,
      status: 'pending',
      action,
      amount: request.amount,
      raw_request: http.redact(toValue(body)),
      raw_response: http.redact(response.body),
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const invoice = requireProviderReference(payment, config.name);
    const headers = bearer(config);
    const http = new Http(config);
    const response = ensureOk(http, await http.get(ctx, base(config) + '/api/v2/getInvoiceData/' + invoice, headers));
    const data = pointer(response.body, '/data').value;
    let paid = false;
    const found = pointer(data, '/paid');
    if (found.found) {
      const v = found.value;
      if (v instanceof JsonNumber) {
        const n = v.toBigInt();
        paid = n !== undefined && n >= I64_MIN && n <= I64_MAX && n === 1n;
      } else if (typeof v === 'boolean') paid = v;
      else if (typeof v === 'string') paid = v === '1' || v.toLowerCase() === 'true';
    }
    const rawStatus = jsonText(data, '/status_text') ?? (paid ? 'paid' : 'unpaid');
    let status: Status = 'pending';
    if (paid) status = 'paid';
    else {
      switch (rawStatus.toLowerCase()) {
        case 'expired':
          status = 'expired';
          break;
        case 'canceled':
        case 'cancelled':
          status = 'cancelled';
          break;
        case 'failed':
          status = 'failed';
          break;
        case 'refunded':
          status = 'refunded';
          break;
      }
    }
    const inquiry = newInquiry(status, rawStatus);
    inquiry.reference = payment.reference;
    inquiry.provider_reference = invoice;
    inquiry.transaction_id = jsonFirstText(data, '/referenceNumber', '/invoice_transaction_id') ?? null;
    let currency = payment.amount.currency;
    const code = jsonText(data, '/currency');
    if (code !== undefined) {
      try {
        currency = parseCurrency(code);
      } catch {
        // keep the payment's currency
      }
    }
    const total = pointer(data, '/total');
    if (total.found) {
      try {
        inquiry.amount = moneyFromJsonMajor(total.value, currency);
      } catch {
        // no amount
      }
    }
    const name = jsonText(data, '/payment_method');
    if (name !== undefined) inquiry.method = methodOf(name);
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const key = config.secret('api_key');
    // Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive as a
    // form.
    let payload: Json | undefined;
    try {
      const v = request.json(config.name);
      if (isObject(v)) payload = v;
    } catch {
      // not JSON
    }
    if (payload === undefined) {
      const form = request.form();
      if (form.length === 0) throw errMissingSignature(config.name);
      const m: Record<string, Json> = {};
      for (const p of form) m[p.name] = p.value;
      payload = m;
    }
    const received = jsonText(payload, '/hashKey');
    if (received === undefined) throw errMissingSignature(config.name);
    const invoice = jsonText(payload, '/invoice_id');
    if (invoice !== undefined) {
      const invoiceKey = jsonText(payload, '/invoice_key') ?? '';
      const method = jsonText(payload, '/payment_method') ?? '';
      const expected = hmacSha256Hex(key, paidHashString(invoice, invoiceKey, method));
      if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
      const rawStatus = jsonText(payload, '/invoice_status') ?? '';
      let status: Status = 'pending';
      switch (rawStatus.toLowerCase()) {
        case 'paid':
          status = 'paid';
          break;
        case 'expired':
          status = 'expired';
          break;
        case 'canceled':
        case 'cancelled':
        case 'unpaid':
          status = 'cancelled';
          break;
        case 'failed':
          status = 'failed';
          break;
      }
      // Only signed fields locate the payment: the invoice id. The status is a hint the pipeline
      // confirms with getInvoiceData.
      const event = newWebhookEvent(config.name, status, rawStatus, invoice + ':' + rawStatus);
      event.provider_reference = invoice;
      event.transaction_id = text(payload, '/referenceNumber');
      event.method = methodOf(method);
      event.raw = redactedValue(payload, config.secretValues());
      return event;
    }
    const referenceId = jsonText(payload, '/referenceId');
    if (referenceId !== undefined) {
      const method = jsonFirstText(payload, '/paymentMethod', '/payment_method') ?? '';
      const expected = hmacSha256Hex(key, expiryHashString(referenceId, method));
      if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
      const rawStatus = jsonText(payload, '/status') ?? 'EXPIRED';
      const status: Status = rawStatus.toLowerCase() === 'expired' ? 'expired' : 'cancelled';
      const event = newWebhookEvent(config.name, status, rawStatus, referenceId + ':' + rawStatus);
      event.transaction_id = referenceId;
      event.method = methodOf(method);
      event.raw = redactedValue(payload, config.secretValues());
      return event;
    }
    // Refund notifications carry no signature at all: reject them.
    throw errMissingSignature(config.name);
  }
}

export const constructors: Record<string, () => Gateway> = {
  fawaterak: () => new FawaterakGateway(),
};
