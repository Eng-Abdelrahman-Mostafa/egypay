/**
 * Paymob: the Intention API (`paymob`) and the legacy Accept API (`paymob_legacy`). Webhooks are
 * signed with HMAC-SHA512 over the transaction's documented fields; returns are signed the same
 * way over the query.
 */
import {
  BaseGateway,
  Http,
  JsonNumber,
  card,
  currencyFacts,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errMissingSignature,
  errNotConfigured,
  firstText as jsonFirstText,
  hostedSession,
  iframe,
  isObject,
  itemsOrTotal,
  kiosk,
  lastNameOrNA,
  firstNameOrNA,
  methodString,
  newInquiry,
  newWebhookEvent,
  optionString,
  parseCurrency,
  pointer,
  primaryMethod,
  redactedValue,
  redirect,
  referenceCode,
  requireTransactionId,
  text as jsonText,
  valueText,
  encodeJson,
  wallet,
  bnpl,
  simpleMethod,
  otherMethod,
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
  type Item,
  type Method,
  type Money,
  type OperationResult,
  type PaymentRef,
  type ProviderResponse,
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { hexEq, hmacSha512Hex, rfc3986 } from '../signature/index.js';

const defaultBase = 'https://accept.paymob.com';

/** The fields Paymob signs, in order. */
export const hmacFields = [
  'amount_cents', 'created_at', 'currency', 'error_occured', 'has_parent_transaction', 'id',
  'integration_id', 'is_3d_secure', 'is_auth', 'is_capture', 'is_refunded',
  'is_standalone_payment', 'is_voided', 'order.id', 'owner', 'pending', 'source_data.pan',
  'source_data.sub_type', 'source_data.type', 'success',
];

const booleanFields = new Set([
  'error_occured', 'has_parent_transaction', 'is_3d_secure', 'is_auth', 'is_capture', 'is_refunded',
  'is_standalone_payment', 'is_voided', 'pending', 'success',
]);

const base = (config: DriverConfig) => config.baseUrl(defaultBase, defaultBase);
const ptr = (field: string) => '/' + field.replaceAll('.', '/');

/** The string a transaction callback's HMAC is computed over. */
export function transactionHmacString(obj: unknown): string {
  let out = '';
  for (const field of hmacFields) {
    const { found, value } = pointer(obj, ptr(field));
    if (booleanFields.has(field)) {
      out += String(found && value === true);
      continue;
    }
    if (found) out += valueText(value);
  }
  return out;
}

/** The string a browser return's HMAC is computed over. */
export function returnHmacString(query: Map<string, string> | Record<string, string>): string {
  const get = (k: string) => (query instanceof Map ? query.get(k) : query[k]);
  let out = '';
  for (const field of hmacFields) {
    if (field === 'order.id') {
      out += get('order') ?? get('order_id') ?? '';
      continue;
    }
    out += get(field) ?? '';
  }
  return out;
}

function hmacOf(config: DriverConfig, message: string): string {
  return hmacSha512Hex(config.secret('hmac_secret'), message);
}

/**
 * A boolean flag, read with the signer's rule (transactionHmacString): only JSON `true` is true. A
 * string "true" signs as `false`, so it must read as `false` too, or a signature over a declined
 * transaction would verify a body that claims success.
 */
function flag(value: unknown, path: string): boolean {
  return pointer(value, path).value === true;
}

function integer(value: unknown, path: string): bigint | undefined {
  const v = pointer(value, path).value;
  if (v instanceof JsonNumber) return v.toBigInt();
  if (typeof v === 'string' && /^[+-]?\d+$/.test(v)) return BigInt(v);
  return undefined;
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

/** A transaction's status and raw status. */
export function transactionStatus(obj: unknown): [Status, string] {
  const amount = integer(obj, '/amount_cents') ?? 0n;
  const refunded = integer(obj, '/refunded_amount_cents') ?? 0n;
  if (flag(obj, '/is_voided')) return ['voided', 'voided'];
  if (flag(obj, '/is_refunded')) {
    if (refunded > 0n && refunded < amount) return ['partially_refunded', 'partially_refunded'];
    return ['refunded', 'refunded'];
  }
  if (flag(obj, '/success')) {
    if (flag(obj, '/is_auth') && !flag(obj, '/is_capture')) return ['authorized', 'authorized'];
    return ['paid', 'success'];
  }
  if (flag(obj, '/pending')) return ['pending', 'pending'];
  return ['failed', 'failed'];
}

function methodOf(obj: unknown): Method | null {
  let kind = jsonText(obj, '/source_data/type');
  if (kind === undefined) return null;
  kind = kind.toLowerCase();
  const sub = (jsonText(obj, '/source_data/sub_type') ?? '').toLowerCase();
  switch (kind) {
    case 'card':
      return card;
    case 'wallet':
      return sub.includes('vodafone') ? wallet('vodafone_cash') : wallet('any');
    case 'aggregator':
    case 'cash_collection':
    case 'kiosk':
      return kiosk('any');
    case 'valu':
      return bnpl('valu');
    case 'apple_pay':
    case 'applepay':
      return simpleMethod('apple_pay');
  }
  return otherMethod(kind);
}

function moneyOf(obj: unknown): Money | null {
  const minor = integer(obj, '/amount_cents');
  if (minor === undefined) return null;
  let currency = 'EGP';
  const code = jsonText(obj, '/currency');
  if (code !== undefined) {
    try {
      currency = parseCurrency(code);
    } catch {
      // keep EGP
    }
  }
  return { minor, currency };
}

function errorFields(body: unknown): [string, string] {
  let message = jsonFirstText(body, '/message', '/detail', '/data/message') ?? '';
  if (message === '' && isObject(body)) {
    const t = encodeJson(body);
    if (t.length > 2) message = t;
  }
  const code = jsonFirstText(body, '/code', '/error_code') ?? '';
  return [code, message];
}

/** The integration ids for the requested methods (`card=123,wallet=456` or bare ids). */
export function integrationIds(config: DriverConfig, methods: Method[]): (JsonNumber | string)[] {
  const raw = config.require('integration_ids');
  const bare: string[] = [];
  const byKind: { kind: string; id: string }[] = [];
  for (let entry of raw.split(',')) {
    entry = entry.trim();
    if (entry === '') continue;
    const eq = entry.indexOf('=');
    if (eq !== -1) byKind.push({ kind: entry.slice(0, eq).trim().toLowerCase(), id: entry.slice(eq + 1).trim() });
    else bare.push(entry);
  }
  let ids: string[] = [];
  if (methods.length === 0) {
    ids = bare.length === 0 ? byKind.map((p) => p.id) : bare;
  } else {
    for (const method of methods) {
      if (method.type === 'other') {
        ids.push(method.value ?? '');
        continue;
      }
      let keys: string[] = [];
      switch (method.type) {
        case 'card':
          keys = ['card'];
          break;
        case 'meeza':
          keys = ['meeza', 'card'];
          break;
        case 'wallet':
          keys = ['wallet'];
          break;
        case 'kiosk':
        case 'fawry_reference':
          keys = ['kiosk'];
          break;
        case 'bank_installments':
          keys = ['installments'];
          break;
        case 'apple_pay':
          keys = ['apple_pay'];
          break;
        case 'instapay':
          keys = ['instapay'];
          break;
        case 'bnpl':
          keys = [method.provider ?? ''];
          break;
      }
      const found = byKind.find((p) => keys.includes(p.kind))?.id ?? '';
      if (found === '') {
        throw errInvalidRequest(
          `no Paymob integration id is configured for ${methodString(method)} (set \`${keys[0] ?? ''}=<id>\` in integration_ids)`,
        );
      }
      ids.push(found);
    }
  }
  if (ids.length === 0) throw errNotConfigured(config.name, 'integration_ids');
  return ids.map((id) => (/^[+-]?\d+$/.test(id) && BigInt(id) < 2n ** 63n ? new JsonNumber(id) : id));
}

const orNA = (value: string | null) => (value === null || value === '' ? 'NA' : value);
const nonEmptyOrNA = (value: string) => (value === '' ? 'NA' : value);

function billingData(request: CheckoutRequest): Record<string, string> {
  const c = request.customer;
  return {
    first_name: firstNameOrNA(c),
    last_name: lastNameOrNA(c),
    email: nonEmptyOrNA(c.email),
    phone_number: nonEmptyOrNA(c.phone),
    street: orNA(c.street),
    building: 'NA',
    floor: 'NA',
    apartment: 'NA',
    city: orNA(c.city),
    country: c.country ?? 'EG',
    state: 'NA',
  };
}

const truncate = (s: string, n: number) => Array.from(s).slice(0, n).join('');

function items(list: Item[], legacy: boolean): Record<string, unknown>[] {
  return list.map((item) => {
    const value: Record<string, unknown> = {
      name: truncate(item.name, 50),
      description: item.description ?? truncate(item.name, 255),
      quantity: item.quantity,
    };
    if (legacy) value.amount_cents = item.unit_price.minor;
    else value.amount = item.unit_price.minor;
    return value;
  });
}

function tokenHeader(config: DriverConfig): Header[] {
  return [{ name: 'Authorization', value: 'Token ' + config.secret('secret_key') }];
}

async function authToken(ctx: Ctx, http: Http, config: DriverConfig): Promise<string> {
  const apiKey = config.secret('api_key');
  const response = http.ensure(
    await http.postJsonReadOnly(ctx, base(config) + '/api/auth/tokens', [], { api_key: apiKey }),
    errorFields,
  );
  const token = jsonText(response.body, '/token');
  if (token === undefined) throw errDecode(config.name, 'the auth response has no token');
  return token;
}

const isDigits = (s: string) => /^[0-9]+$/.test(s);

async function inquireOrder(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
  const http = new Http(config);
  const token = await authToken(ctx, http, config);
  const body: Record<string, unknown> = { auth_token: token, merchant_order_id: payment.reference };
  if (payment.provider_reference !== null && isDigits(payment.provider_reference)) {
    body.order_id = payment.provider_reference;
  }
  let response = await http.postJsonReadOnly(
    ctx,
    base(config) + '/api/ecommerce/orders/transaction_inquiry',
    [{ name: 'Authorization', value: 'Bearer ' + token }],
    body,
  );
  if (response.status === 404) {
    return newInquiry('pending', 'not_found', { reference: payment.reference, raw: http.redact(response.body) });
  }
  response = http.ensure(response, errorFields);
  return inquiryFromTransaction(http, response.body, payment);
}

function inquiryFromTransaction(http: Http, obj: unknown, payment: PaymentRef): Inquiry {
  const [status, raw] = transactionStatus(obj);
  const inquiry = newInquiry(status, raw);
  inquiry.reference = firstText(obj, '/order/merchant_order_id', '/merchant_order_id') ?? payment.reference;
  inquiry.provider_reference = firstText(obj, '/order/id', '/order');
  inquiry.transaction_id = text(obj, '/id');
  inquiry.amount = moneyOf(obj);
  const refunded = integer(obj, '/refunded_amount_cents');
  if (refunded !== undefined) inquiry.refunded = { minor: refunded, currency: inquiry.amount?.currency ?? 'EGP' };
  inquiry.method = methodOf(obj);
  inquiry.raw = http.redact(obj);
  return inquiry;
}

function operationResult(http: Http, response: ProviderResponse, amount: Money): OperationResult {
  const body = response.body;
  const status = flag(body, '/success') ? 'succeeded' : flag(body, '/pending') ? 'pending' : 'failed';
  return { status, provider_id: text(body, '/id'), amount, raw: http.redact(body) };
}

const tokenFields = ['card_subtype', 'created_at', 'email', 'id', 'masked_pan', 'merchant_id', 'order_id', 'token'];

function parseTransactionCallback(config: DriverConfig, request: IncomingRequest): WebhookEvent {
  const received = request.queryValue('hmac') ?? request.header('hmac');
  if (received === undefined) throw errMissingSignature(config.name);
  const payload = request.json(config.name);
  const kind = jsonText(payload, '/type') ?? 'TRANSACTION';
  const objFound = pointer(payload, '/obj');
  if (!objFound.found) throw errDecode(config.name, 'the callback has no `obj`');
  const obj = objFound.value;
  let message: string;
  if (kind.toUpperCase() === 'TOKEN') {
    message = '';
    for (const key of tokenFields) {
      const f = pointer(obj, '/' + key);
      if (f.found) message += valueText(f.value);
    }
  } else {
    message = transactionHmacString(obj);
  }
  const expected = hmacOf(config, message);
  if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
  if (kind.toUpperCase() !== 'TRANSACTION') {
    throw errInvalidRequest(`Paymob \`${kind}\` callbacks are not payment events`);
  }
  const [status, raw] = transactionStatus(obj);
  const id = jsonText(obj, '/id') ?? '';
  const event = newWebhookEvent(config.name, status, raw, `${id}:${status}`);
  if (status === 'refunded' || status === 'partially_refunded') event.kind = 'refund';
  else if (status === 'voided') event.kind = 'void';
  event.provider_reference = text(obj, '/order/id');
  event.transaction_id = id;
  event.amount = moneyOf(obj);
  if (event.kind === 'refund') {
    const minor = integer(obj, '/refunded_amount_cents');
    if (minor !== undefined && minor > 0n) event.amount = { minor, currency: event.amount?.currency ?? 'EGP' };
  }
  event.method = methodOf(obj);
  event.raw = redactedValue(payload, config.secretValues());
  return event;
}

function parseReturn(config: DriverConfig, request: IncomingRequest): ReturnOutcome {
  const fields = request.fields();
  const received = fields.get('hmac');
  if (received === undefined) throw errMissingSignature(config.name);
  const expected = hmacOf(config, returnHmacString(fields));
  if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
  const reference = fields.get('merchant_order_id');
  return {
    verified: true,
    reference: reference === undefined || reference === '' ? null : reference,
    provider_reference: fields.get('order') ?? fields.get('order_id') ?? null,
  };
}

async function operationAuth(
  ctx: Ctx,
  http: Http,
  config: DriverConfig,
  body: Record<string, unknown>,
  authInBody: boolean,
): Promise<Header[]> {
  if (!authInBody) return tokenHeader(config);
  body.auth_token = await authToken(ctx, http, config);
  return [];
}

async function refundTransaction(
  ctx: Ctx,
  config: DriverConfig,
  payment: PaymentRef,
  request: RefundRequest,
  authInBody: boolean,
): Promise<OperationResult> {
  const http = new Http(config);
  const transaction = requireTransactionId(payment, config.name);
  const body: Record<string, unknown> = { transaction_id: transaction, amount_cents: request.amount.minor };
  const headers = await operationAuth(ctx, http, config, body, authInBody);
  const response = http.ensure(
    await http.postJson(ctx, base(config) + '/api/acceptance/void_refund/refund', headers, body),
    errorFields,
  );
  return operationResult(http, response, request.amount);
}

async function voidTransaction(
  ctx: Ctx,
  config: DriverConfig,
  payment: PaymentRef,
  authInBody: boolean,
): Promise<OperationResult> {
  const http = new Http(config);
  const transaction = requireTransactionId(payment, config.name);
  const body: Record<string, unknown> = { transaction_id: transaction };
  const headers = await operationAuth(ctx, http, config, body, authInBody);
  const response = http.ensure(
    await http.postJson(ctx, base(config) + '/api/acceptance/void_refund/void', headers, body),
    errorFields,
  );
  return operationResult(http, response, payment.amount);
}

function capabilities(legacy: boolean): Capabilities {
  return {
    operations: ['checkout', 'inquire', 'refund', 'void', 'webhook', 'return'],
    methods: legacy
      ? ['card', 'wallet', 'kiosk']
      : ['card', 'wallet', 'kiosk', 'bnpl', 'bank_installments', 'apple_pay', 'meeza'],
    signature_covers_outcome: true,
    signed_timestamp: false,
    partial_refunds: true,
    currencies: currencyFacts(),
  };
}

/** Paymob's Intention API. */
export class PaymobGateway extends BaseGateway {
  constructor() {
    super('paymob');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key', 'api_key', 'hmac_secret'],
      options: ['public_key', 'integration_ids', 'base_url', 'checkout_url'],
      required: ['secret_key', 'public_key', 'hmac_secret', 'integration_ids'],
    };
  }

  capabilities(): Capabilities {
    return capabilities(false);
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const publicKey = config.require('public_key');
    const headers = tokenHeader(config);
    const methods = integrationIds(config, request.methods);
    const extras: Record<string, unknown> = { reference: request.reference, ...request.metadata };
    const body: Record<string, unknown> = {
      amount: request.amount.minor,
      currency: request.amount.currency,
      payment_methods: methods,
      items: items(itemsOrTotal(request), false),
      billing_data: billingData(request),
      special_reference: request.reference,
      extras,
    };
    if (request.webhook_url !== null) body.notification_url = request.webhook_url;
    if (request.return_url !== null) body.redirection_url = request.return_url;
    if (request.expires_in !== null) body.expiration = request.expires_in;
    const http = new Http(config);
    const response = http.ensure(await http.postJson(ctx, base(config) + '/v1/intention/', headers, body), errorFields);
    const clientSecret = jsonText(response.body, '/client_secret');
    if (clientSecret === undefined) throw errDecode(config.name, 'the intention has no client_secret');
    const checkoutBase = config.get('checkout_url') ?? base(config) + '/unifiedcheckout/';
    const url = `${checkoutBase}?publicKey=${rfc3986(publicKey)}&clientSecret=${rfc3986(clientSecret)}`;
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: firstText(response.body, '/intention_order_id', '/id'),
      status: 'pending',
      action: hostedSession(clientSecret, url, null, publicKey),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(response.body),
    };
  }

  inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    return inquireOrder(ctx, config, payment);
  }

  override refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    return refundTransaction(ctx, config, payment, request, false);
  }

  override void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    return voidTransaction(ctx, config, payment, false);
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    return parseTransactionCallback(config, request);
  }

  override async verifyReturn(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    return parseReturn(config, request);
  }
}

/** Paymob's legacy Accept API: order, payment key, then an iframe, wallet or kiosk payment. */
export class PaymobLegacyGateway extends BaseGateway {
  constructor() {
    super('paymob_legacy');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['api_key', 'hmac_secret'],
      options: ['integration_ids', 'iframe_id', 'base_url'],
      required: ['api_key', 'hmac_secret', 'integration_ids'],
    };
  }

  capabilities(): Capabilities {
    return capabilities(true);
  }

  private async pay(ctx: Ctx, http: Http, config: DriverConfig, source: Record<string, unknown>, token: string): Promise<ProviderResponse> {
    const response = await http.postJson(ctx, base(config) + '/api/acceptance/payments/pay', [], {
      source,
      payment_token: token,
    });
    return http.ensure(response, errorFields);
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const http = new Http(config);
    const method = primaryMethod(request) ?? card;
    const ids = integrationIds(config, [method]);
    if (ids.length === 0) throw errNotConfigured(config.name, 'integration_ids');
    const integration = ids[0];
    const token = await authToken(ctx, http, config);
    const bearer: Header[] = [{ name: 'Authorization', value: 'Bearer ' + token }];
    const orderBody: Record<string, unknown> = {
      auth_token: token,
      delivery_needed: false,
      amount_cents: request.amount.minor,
      currency: request.amount.currency,
      merchant_order_id: request.reference,
      items: items(itemsOrTotal(request), true),
    };
    const order = http.ensure(await http.postJson(ctx, base(config) + '/api/ecommerce/orders', bearer, orderBody), errorFields);
    const orderId = jsonText(order.body, '/id');
    if (orderId === undefined) throw errDecode(config.name, 'the order has no id');
    const keyBody: Record<string, unknown> = {
      auth_token: token,
      amount_cents: request.amount.minor,
      expiration: request.expires_in ?? 3600,
      order_id: orderId,
      billing_data: billingData(request),
      currency: request.amount.currency,
      integration_id: integration,
      lock_order_when_paid: true,
    };
    const key = http.ensure(await http.postJson(ctx, base(config) + '/api/acceptance/payment_keys', bearer, keyBody), errorFields);
    const paymentToken = jsonText(key.body, '/token');
    if (paymentToken === undefined) throw errDecode(config.name, 'the payment key response has no token');
    let action: Action;
    let status: Status = 'pending';
    let last: unknown;
    switch (method.type) {
      case 'wallet': {
        const phone = optionString(request, 'wallet_phone') ?? request.customer.phone;
        if (phone.trim() === '') {
          throw errInvalidRequest("a wallet payment needs the customer's phone (or the `wallet_phone` option)");
        }
        const pay = await this.pay(ctx, http, config, { identifier: phone, subtype: 'WALLET' }, paymentToken);
        const url = jsonFirstText(pay.body, '/redirect_url', '/iframe_redirection_url');
        if (url === undefined) throw errDecode(config.name, 'the wallet response has no redirect_url');
        action = redirect(url);
        status = 'requires_action';
        last = pay.body;
        break;
      }
      case 'kiosk':
      case 'fawry_reference': {
        const pay = await this.pay(ctx, http, config, { identifier: 'AGGREGATOR', subtype: 'AGGREGATOR' }, paymentToken);
        const code = jsonFirstText(pay.body, '/data/bill_reference', '/bill_reference');
        if (code === undefined) throw errDecode(config.name, 'the kiosk response has no bill_reference');
        action = referenceCode(code, 'kiosk', null, null);
        last = pay.body;
        break;
      }
      default: {
        const frame = config.require('iframe_id');
        action = iframe(`${base(config)}/api/acceptance/iframes/${frame}?payment_token=${paymentToken}`);
        last = key.body;
      }
    }
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: orderId,
      status,
      action,
      amount: request.amount,
      raw_request: http.redact({ order: orderBody, payment_key: keyBody }),
      raw_response: http.redact({ order: order.body, payment: last }),
    };
  }

  inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    return inquireOrder(ctx, config, payment);
  }

  override refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    return refundTransaction(ctx, config, payment, request, true);
  }

  override void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    return voidTransaction(ctx, config, payment, true);
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    return parseTransactionCallback(config, request);
  }

  override async verifyReturn(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    return parseReturn(config, request);
  }
}

export const constructors: Record<string, () => Gateway> = {
  paymob: () => new PaymobGateway(),
  paymob_legacy: () => new PaymobLegacyGateway(),
};
