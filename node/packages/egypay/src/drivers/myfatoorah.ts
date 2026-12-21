/**
 * MyFatoorah: the hosted payment page (`POST /v3/payments`), invoice inquiry
 * (`GET /v3/invoices/…`), refunds (`POST /v3/refunds`), the methods and service charges
 * `InitiatePayment` lists for an amount (fed into the payment picker), and version 2 webhooks
 * signed with `MyFatoorah-Signature`.
 *
 * Credentials: `api_key` (the `Authorization: Bearer` token) and `webhook_secret` (the secret the
 * webhook v2 signature is keyed with). Options: `country` (the live host: `EGY` (default)
 * `api-eg.myfatoorah.com`; `KWT`, `BHR`, `OMN`, `JOR` `api.myfatoorah.com`; `SAU` `api-sa…`;
 * `ARE` `api-ae…`; `QAT` `api-qa…`; every country tests on `apitest.myfatoorah.com`) and
 * `base_url`.
 *
 * The webhook signature covers the invoice id, the invoice and transaction statuses and the
 * payment id, but not the amount, so `signature_covers_outcome` is false: a verified webhook only
 * says which invoice to ask about, and the payment settles from the invoice inquiry. The browser
 * return carries an unsigned `paymentId`; the return URL also carries the reference, which only
 * triggers that inquiry.
 *
 * A refund is a request MyFatoorah's finance team reviews: it starts pending.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  card,
  currencyFacts,
  encodeJson,
  errConfig,
  errDecode,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  isObject,
  moneyDecimal,
  moneyFromJsonMajor,
  newInquiry,
  newWebhookEvent,
  numberText,
  otherMethod,
  parseCurrency,
  pointer,
  primaryMethod,
  redactedValue,
  redirect,
  requireTransactionId,
  simpleMethod,
  text as jsonText,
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
  type ProviderMethod,
  type ProviderResponse,
  type RefundRequest,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { exactEq, hmacSha256Base64, rfc3986 } from '../signature/index.js';

/** The webhook signature header. */
export const signatureHeader = 'myfatoorah-signature';

/** The webhook version header (only `v2` is accepted). */
export const versionHeader = 'myfatoorah-webhook-version';

/** The test host every country shares. */
export const testHost = 'https://apitest.myfatoorah.com';

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);
const U64_MAX = 2n ** 64n - 1n;

/**
 * The live API host for a country (ISO 3166 alpha-3), as MyFatoorah's library configures it
 * (config error for a country MyFatoorah doesn't serve).
 */
export function liveHost(country: string): string {
  const upper = country.toUpperCase();
  switch (upper) {
    case 'EGY':
      return 'https://api-eg.myfatoorah.com';
    case 'KWT':
    case 'BHR':
    case 'OMN':
    case 'JOR':
      return 'https://api.myfatoorah.com';
    case 'SAU':
      return 'https://api-sa.myfatoorah.com';
    case 'ARE':
      return 'https://api-ae.myfatoorah.com';
    case 'QAT':
      return 'https://api-qa.myfatoorah.com';
  }
  throw errConfig(`MyFatoorah has no API host for country \`${upper}\` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)`);
}

function base(config: DriverConfig): string {
  const url = config.get('base_url');
  if (url !== undefined) return url.replace(/\/+$/, '');
  if (config.mode !== 'live') return testHost;
  return liveHost(config.getOr('country', 'EGY'));
}

const isInt = (t: string) => /^[+-]?\d+$/.test(t);

/**
 * A JSON value as PHP's sprintf('%s', …) writes it into the signed string (the way MyFatoorah's
 * library builds it): null and false are empty, true is 1, whole floats have no fraction.
 */
function phpText(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'boolean') return value ? '1' : '';
  if (typeof value === 'string') return value;
  if (value instanceof JsonNumber) {
    const t = value.text;
    if (isInt(t)) {
      const n = BigInt(t);
      if ((n >= I64_MIN && n <= I64_MAX) || (n >= 0n && n <= U64_MAX && !t.startsWith('-'))) return t;
    }
    const f = Number(t);
    if (Number.isFinite(f) && f === Math.trunc(f) && Math.abs(f) < 1e15) return BigInt(f).toString();
    return numberText(value);
  }
  return encodeJson(value);
}

/** The signed fields of a version 2 webhook, in MyFatoorah's order, per event code. */
function signedFields(code: bigint): string[] | undefined {
  switch (code) {
    case 1n:
      return ['Invoice.Id', 'Invoice.Status', 'Transaction.Status', 'Transaction.PaymentId', 'Invoice.ExternalIdentifier'];
    case 2n:
      return ['Refund.Id', 'Refund.Status', 'Amount.ValueInBaseCurrency', 'ReferencedInvoice.Id'];
    case 3n:
      return ['Deposit.Reference', 'Deposit.ValueInBaseCurrency', 'Deposit.NumberOfTransactions'];
    case 4n:
      return ['Supplier.Code', 'KycDecision.Status'];
    case 5n:
      return ['Recurring.Id', 'Recurring.Status', 'Recurring.InitialInvoiceId'];
  }
  return undefined;
}

/** An object's member (not found for a non-object). */
function get(value: unknown, key: string): { found: boolean; value: unknown } {
  if (!isObject(value) || !Object.prototype.hasOwnProperty.call(value, key)) return { found: false, value: undefined };
  return { found: true, value: value[key] };
}

function field(data: unknown, path: string): { found: boolean; value: unknown } {
  let current = data;
  for (const key of path.split('.')) {
    const next = get(current, key);
    if (!next.found) return next;
    current = next.value;
  }
  return { found: true, value: current };
}

/**
 * The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order,
 * `Name=value` joined with `,` (a missing or null value is empty). Undefined for an event code
 * MyFatoorah doesn't document.
 */
export function webhookSignatureString(code: bigint, data: unknown): string | undefined {
  const fields = signedFields(code);
  if (fields === undefined) return undefined;
  return fields
    .map((name) => {
      const f = field(data, name);
      return name + '=' + (f.found ? phpText(f.value) : '');
    })
    .join(',');
}

/** The `MyFatoorah-Signature` of a version 2 webhook: base64(HMAC_SHA256(secret, string)). */
export function webhookSignature(secret: string, code: bigint, data: unknown): string | undefined {
  const message = webhookSignatureString(code, data);
  if (message === undefined) return undefined;
  return hmacSha256Base64(secret, message);
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const textOr = (value: unknown, path: string): string => jsonText(value, path) ?? '';
const equalFold = (a: string, b: string) => a.toLowerCase() === b.toLowerCase();

function errorFields(body: unknown): [string, string] {
  let errs = get(body, 'ValidationErrors');
  if (!errs.found) errs = get(body, 'FieldsErrors');
  let message = '';
  if (Array.isArray(errs.value)) {
    message = errs.value.map((e) => textOr(e, '/Name') + ': ' + textOr(e, '/Error')).join('; ');
  }
  if (message === '') message = jsonFirstText(body, '/Data/ErrorMessage', '/Message') ?? '';
  const code = jsonFirstText(body, '/Data/ErrorCode', '/ErrorCode') ?? '';
  return [code, message];
}

/** The response if it is 2xx and `IsSuccess` isn't false (MyFatoorah's own success test). */
function ensureOk(http: Http, response: ProviderResponse): ProviderResponse {
  response = http.ensure(response, errorFields);
  let refused = false;
  const v = get(response.body, 'IsSuccess');
  if (v.found) {
    if (typeof v.value === 'boolean') refused = !v.value;
    else if (typeof v.value === 'string') refused = !equalFold(v.value, 'true');
  }
  if (refused) throw http.providerError(response, errorFields);
  return response;
}

function bearer(config: DriverConfig): Header[] {
  return [{ name: 'Authorization', value: 'Bearer ' + config.secret('api_key') }];
}

const amountNumber = (m: Money) => new JsonNumber(numberText(new JsonNumber(moneyDecimal(m))));

/** The `PaymentMethod` value `POST /v3/payments` takes; undefined shows every enabled method. */
function v3Method(method: Method): string | undefined {
  switch (method.type) {
    case 'card':
      return 'CARD';
    case 'apple_pay':
      return 'APPLE_PAY';
    case 'other':
      return (method.value ?? '').toUpperCase();
  }
  return undefined;
}

/** The method an `InitiatePayment` code selects, when `POST /v3/payments` can target it. */
function methodOfCode(code: string): Method | undefined {
  switch (code.toLowerCase()) {
    case 'vm':
      return card;
    case 'ap':
      return simpleMethod('apple_pay');
    case 'gp':
      return otherMethod('GOOGLE_PAY');
    case 'kn':
      return otherMethod('KNET');
  }
  return undefined;
}

function methodOfName(name: string): Method {
  const upper = name.toUpperCase().replaceAll(' ', '').replaceAll('_', '');
  if (upper.includes('VISA') || upper.includes('MASTER') || upper === 'CARD') return card;
  if (upper.includes('APPLEPAY')) return simpleMethod('apple_pay');
  return otherMethod(name.toLowerCase());
}

function withReference(url: string, reference: string): string {
  return url + (url.includes('?') ? '&' : '?') + 'reference=' + reference;
}

function moneyOrNull(value: unknown, currency: string): Money | null {
  try {
    return moneyFromJsonMajor(value, currency);
  } catch {
    return null;
  }
}

function currencyOrNull(code: string): string | null {
  try {
    return parseCurrency(code);
  } catch {
    return null;
  }
}

/**
 * The inquiry an invoice (`GET /v3/invoices/…`) answers, after checking it is this payment's
 * (decode error when the invoice is another payment's or has no status).
 */
export function invoiceInquiry(driver: string, body: unknown, payment: PaymentRef): Inquiry {
  const data = get(body, 'Data').value;
  const invoice = get(data, 'Invoice').value;
  const id = jsonText(invoice, '/Id');
  if (id === undefined) throw errDecode(driver, 'the invoice has no Id');
  // The answer must be about this payment: the stored invoice id, and the reference sent as the
  // external identifier.
  if (payment.provider_reference !== null && payment.provider_reference !== id) {
    throw errDecode(driver, `asked for invoice Some(${JSON.stringify(payment.provider_reference)}), MyFatoorah answered ${id}`);
  }
  const external = jsonText(invoice, '/ExternalIdentifier');
  if (external !== undefined && external !== payment.reference) {
    throw errDecode(driver, `the invoice belongs to \`${external}\`, not \`${payment.reference}\``);
  }
  let rawStatus = jsonText(invoice, '/Status');
  if (rawStatus === undefined) throw errDecode(driver, 'the invoice has no Status');
  rawStatus = rawStatus.toUpperCase();
  const list = get(data, 'Transactions').value;
  const transactions: unknown[] = Array.isArray(list) ? list : [];
  const withStatus = (wanted: string): unknown => {
    for (const t of transactions) {
      const s = jsonText(t, '/Status');
      if (s !== undefined && equalFold(s, wanted)) return t;
    }
    return null;
  };
  const success = withStatus('SUCCESS');
  const authorized = withStatus('AUTHORIZE');
  const last = transactions.length > 0 ? transactions[transactions.length - 1] : null;
  const lastStatus = jsonText(last, '/Status');
  const lastFailed = lastStatus !== undefined && equalFold(lastStatus, 'FAILED');
  // Paid only with a successful transaction, as MyFatoorah's own library decides.
  let status: Status;
  let transaction: unknown;
  if (rawStatus === 'PAID' && success !== null) [status, transaction] = ['paid', success];
  else if (authorized !== null && rawStatus !== 'CANCELED') [status, transaction] = ['authorized', authorized];
  else if (rawStatus === 'CANCELED' || rawStatus === 'CANCELLED' || rawStatus === 'EXPIRED') [status, transaction] = ['expired', last];
  else if (lastFailed) [status, transaction] = ['failed', last];
  else [status, transaction] = ['pending', last];
  const inquiry = newInquiry(status, rawStatus);
  inquiry.reference = payment.reference;
  inquiry.provider_reference = id;
  inquiry.transaction_id = text(transaction, '/PaymentId');
  const name = jsonText(transaction, '/PaymentMethod');
  if (name !== undefined) inquiry.method = methodOfName(name);
  const amount = get(data, 'Amount').value;
  const money = (value: string, currencyPtr: string): Money | null => {
    const code = jsonText(amount, currencyPtr);
    if (code === undefined) return null;
    const currency = currencyOrNull(code);
    if (currency === null) return null;
    const v = get(amount, value);
    if (!v.found) return null;
    return moneyOrNull(v.value, currency);
  };
  // The order was created in the payment's currency (`DisplayCurrency`); the base currency only
  // answers when it is the same one.
  const display = money('ValueInDisplayCurrency', '/DisplayCurrency');
  if (display !== null && display.currency === payment.amount.currency) inquiry.amount = display;
  else inquiry.amount = money('ValueInBaseCurrency', '/BaseCurrency');
  inquiry.raw = redactedValue(body, []);
  return inquiry;
}

function saturatingAdd(a: bigint, b: bigint): bigint {
  const sum = a + b;
  if (sum > I64_MAX) return I64_MAX;
  if (sum < I64_MIN) return I64_MIN;
  return sum;
}

/**
 * The refunded total a `GetRefundStatus` answer reports: refunds in the `Refunded` state, in the
 * account's base currency (null when there is none or it can't be read).
 */
export function refundedTotal(body: unknown): Money | null {
  const results = pointer(body, '/Data/RefundStatusResult').value;
  if (!Array.isArray(results)) return null;
  let total: Money | null = null;
  for (const refund of results) {
    const s = jsonText(refund, '/RefundStatus');
    if (s === undefined || !equalFold(s, 'Refunded')) continue;
    const code = jsonText(refund, '/BaseCurrency');
    if (code === undefined) return null;
    const currency = currencyOrNull(code);
    if (currency === null) return null;
    let v = get(refund, 'RefundAmount');
    if (!v.found) {
      v = get(refund, 'Amount');
      if (!v.found) return null;
    }
    const m = moneyOrNull(v.value, currency);
    if (m === null) return null;
    if (total === null) total = m;
    else if (total.currency === m.currency) total = { minor: saturatingAdd(total.minor, m.minor), currency: total.currency };
    else return null;
  }
  return total;
}

/** The methods an `InitiatePayment` answer lists, with their service charges. */
export function listedMethods(body: unknown, amount: Money): ProviderMethod[] {
  const value = pointer(body, '/Data/PaymentMethods').value;
  const methods: unknown[] = Array.isArray(value) ? value : [];
  const listed: ProviderMethod[] = [];
  for (const entry of methods) {
    const code = jsonText(entry, '/PaymentMethodCode');
    if (code === undefined) continue;
    const method = methodOfCode(code);
    if (method === undefined) continue;
    if (listed.some((l) => l.method.type === method.type && l.method.value === method.value)) continue;
    let currency = amount.currency;
    const iso = jsonText(entry, '/CurrencyIso');
    if (iso !== undefined) currency = currencyOrNull(iso) ?? currency;
    let charge: Money = { minor: 0n, currency };
    const sc = get(entry, 'ServiceCharge');
    if (sc.found) charge = moneyOrNull(sc.value, currency) ?? charge;
    let total: Money = { minor: saturatingAdd(amount.minor, charge.minor), currency };
    const ta = get(entry, 'TotalAmount');
    if (ta.found) total = moneyOrNull(ta.value, currency) ?? total;
    listed.push({
      method,
      code,
      label: jsonFirstText(entry, '/PaymentMethodEn', '/PaymentMethodAr') ?? '',
      service_charge: charge,
      total,
      image_url: text(entry, '/ImageUrl'),
    });
  }
  return listed;
}

async function refundStatus(ctx: Ctx, config: DriverConfig, invoice: string): Promise<Money | null> {
  const root = base(config);
  const headers = bearer(config);
  const http = new Http(config);
  const response = await http.postJsonReadOnly(ctx, root + '/v2/GetRefundStatus', headers, {
    Key: invoice,
    KeyType: 'InvoiceId',
  });
  // An invoice with no refunds may answer with a refusal: that is no refund.
  let ok: ProviderResponse;
  try {
    ok = ensureOk(http, response);
  } catch {
    return null;
  }
  return refundedTotal(ok.body);
}

/** The MyFatoorah driver. */
export class MyFatoorahGateway extends BaseGateway {
  constructor() {
    super('myfatoorah');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['api_key', 'webhook_secret'],
      options: ['country', 'base_url'],
      required: ['api_key', 'webhook_secret'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'webhook'],
      methods: ['card', 'apple_pay'],
      signature_covers_outcome: false,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  /** Create a payment and redirect to its page. */
  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const headers = bearer(config);
    const customer = request.customer;
    const customerJson: Record<string, unknown> = { Reference: request.reference };
    const name = `${customer.first_name} ${customer.last_name}`.trim();
    if (name !== '') customerJson.Name = name;
    if (customer.email !== '') customerJson.Email = customer.email;
    const urls: Record<string, unknown> = {};
    if (request.return_url !== null) urls.Redirection = withReference(request.return_url, request.reference);
    if (request.webhook_url !== null) urls.Webhook = request.webhook_url;
    const body: Record<string, unknown> = {
      Order: {
        Amount: amountNumber(request.amount),
        Currency: request.amount.currency,
        ExternalIdentifier: request.reference,
      },
      Customer: customerJson,
      IntegrationUrls: urls,
      Language: request.language.toUpperCase(),
    };
    const primary = primaryMethod(request);
    if (primary !== undefined) {
      const method = v3Method(primary);
      if (method !== undefined) body.PaymentMethod = method;
    }
    const root = base(config);
    const http = new Http(config);
    const response = ensureOk(http, await http.postJson(ctx, root + '/v3/payments', headers, body));
    const data = get(response.body, 'Data').value;
    const invoice = jsonText(data, '/InvoiceId');
    if (invoice === undefined) throw errDecode(config.name, 'the payment has no InvoiceId');
    const url = jsonText(data, '/PaymentURL');
    if (url === undefined) throw errDecode(config.name, 'the payment has no PaymentURL');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: invoice,
      // Even a payment MyFatoorah reports complete settles only from the inquiry.
      status: 'pending',
      action: redirect(url),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  /**
   * Read the invoice (by its id, or by the reference sent as its external identifier) and, for a
   * paid or authorised one, the refunds made since.
   */
  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const root = base(config);
    // Without the invoice id (the create call's answer was lost), find the invoice by the
    // reference sent as its external identifier.
    const url =
      payment.provider_reference !== null
        ? root + '/v3/invoices/' + rfc3986(payment.provider_reference)
        : root + '/v3/invoices/externalIdentifier/' + rfc3986(payment.reference);
    const headers = bearer(config);
    const http = new Http(config);
    const response = ensureOk(http, await http.get(ctx, url, headers));
    const inquiry = invoiceInquiry(config.name, response.body, payment);
    if ((inquiry.status === 'paid' || inquiry.status === 'authorized') && inquiry.provider_reference !== null) {
      // Refunds made since (by egypay or in the portal), as MyFatoorah reports them. A failed
      // lookup leaves the refunded amount unknown.
      try {
        inquiry.refunded = await refundStatus(ctx, config, inquiry.provider_reference);
      } catch {
        // unknown
      }
    }
    return inquiry;
  }

  /** Request a refund (reviewed by MyFatoorah: it starts pending). */
  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    const paymentId = requireTransactionId(payment, config.name);
    const body: Record<string, unknown> = {
      PaymentId: paymentId,
      Amount: amountNumber(request.amount),
      ExternalIdentifier: request.refund_reference,
    };
    if (request.reason !== null) body.Comment = request.reason;
    const root = base(config);
    const headers = bearer(config);
    const http = new Http(config);
    const response = ensureOk(http, await http.postJson(ctx, root + '/v3/refunds', headers, body));
    const refund = pointer(response.body, '/Data/Refund').value;
    // A refund is a request MyFatoorah reviews: it starts pending.
    let status: OperationStatus = 'pending';
    switch (textOr(refund, '/Status').toUpperCase()) {
      case 'REFUNDED':
        status = 'succeeded';
        break;
      case 'CANCELED':
      case 'CANCELLED':
      case 'REJECTED':
        status = 'failed';
        break;
    }
    return { status, provider_id: text(refund, '/Id'), amount: request.amount, raw: http.redact(response.body) };
  }

  /** The methods `InitiatePayment` offers for amount, with their service charges. */
  override async providerMethods(ctx: Ctx, config: DriverConfig, amount: Money): Promise<ProviderMethod[]> {
    const http = new Http(config);
    const body = { InvoiceAmount: amountNumber(amount), CurrencyIso: amount.currency };
    const root = base(config);
    const headers = bearer(config);
    const response = ensureOk(http, await http.postJsonReadOnly(ctx, root + '/v2/InitiatePayment', headers, body));
    return listedMethods(response.body, amount);
  }

  /**
   * Verify a version 2 webhook and normalise it. Only the signed fields are read: the invoice id
   * locates the payment and the inquiry settles it.
   */
  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const received = request.header(signatureHeader);
    if (received === undefined) throw errMissingSignature(config.name);
    const secret = config.secret('webhook_secret');
    const version = request.header(versionHeader);
    if (version === undefined || !equalFold(version.trim(), 'v2')) {
      // Version 1 signs a different string; this driver verifies version 2 only.
      throw errMissingSignature(config.name);
    }
    const payload = request.json(config.name);
    const codeValue = pointer(payload, '/Event/Code').value;
    let codeText: string;
    if (codeValue instanceof JsonNumber) codeText = codeValue.text;
    else if (typeof codeValue === 'string') codeText = codeValue;
    else throw errMissingSignature(config.name);
    if (!isInt(codeText)) throw errMissingSignature(config.name);
    const code = BigInt(codeText);
    if (code > I64_MAX || code < I64_MIN) throw errMissingSignature(config.name);
    const data = get(payload, 'Data');
    if (!data.found || !isObject(data.value)) throw errMissingSignature(config.name);
    const expected = webhookSignature(secret, code, data.value);
    if (expected === undefined) throw errMissingSignature(config.name);
    if (!exactEq(expected, received)) throw errInvalidSignature(config.name);
    const signed = (path: string): string => {
      const f = field(data.value, path);
      return f.found ? phpText(f.value) : '';
    };
    const orNull = (s: string) => (s === '' ? null : s);
    let event: WebhookEvent;
    switch (code) {
      case 1n: {
        const rawStatus = signed('Transaction.Status').toUpperCase();
        let status: Status = 'pending';
        switch (rawStatus) {
          case 'SUCCESS':
            status = 'paid';
            break;
          case 'AUTHORIZE':
            status = 'authorized';
            break;
          case 'FAILED':
            status = 'failed';
            break;
          case 'CANCELED':
          case 'CANCELLED':
            status = 'expired';
            break;
        }
        const invoice = signed('Invoice.Id');
        const paymentId = signed('Transaction.PaymentId');
        event = newWebhookEvent(config.name, status, rawStatus, `${invoice}:${paymentId}:${rawStatus}`);
        // Only the signed invoice id locates the payment; the status is a hint the invoice
        // inquiry confirms.
        event.provider_reference = orNull(invoice);
        event.transaction_id = orNull(paymentId);
        break;
      }
      case 2n: {
        const rawStatus = signed('Refund.Status').toUpperCase();
        const status: Status = rawStatus === 'REFUNDED' ? 'refunded' : 'paid';
        event = newWebhookEvent(config.name, status, 'refund:' + rawStatus, `refund:${signed('Refund.Id')}:${rawStatus}`);
        event.kind = 'refund';
        event.provider_reference = orNull(signed('ReferencedInvoice.Id'));
        break;
      }
      default: {
        // Deposits, supplier KYC and recurring events are verified, then ignored: they locate no
        // payment.
        const c = code.toString();
        event = newWebhookEvent(config.name, 'pending', 'event:' + c, `event:${c}:${expected}`);
      }
    }
    event.raw = redactedValue(payload, config.secretValues());
    return event;
  }
}

export const constructors: Record<string, () => Gateway> = {
  myfatoorah: () => new MyFatoorahGateway(),
};
