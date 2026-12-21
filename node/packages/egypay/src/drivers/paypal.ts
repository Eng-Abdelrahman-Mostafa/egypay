/**
 * PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved
 * order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against
 * PayPal's signing certificate.
 *
 * Credentials: `client_id`, `client_secret`. Options: `webhook_id` (required, part of every signed
 * message), `base_url`, `verify` (`local`, the default, or `postback`), `cert_hosts`
 * (comma-separated hosts the signing certificate may come from), `webhook_tolerance` (seconds,
 * default 4 days), `accept_simulator` (sandbox only), `brand_name`, `expires_in` (seconds before
 * an unapproved order counts as expired, default 3 hours), `vault`.
 *
 * An approved order isn't paid until the merchant captures it: egypay captures it once.
 */
import { X509Certificate, verify as rsaVerify, constants as cryptoConstants } from 'node:crypto';
import { crc32 } from 'node:zlib';
import {
  BaseGateway,
  Http,
  JsonNumber,
  awaitApproval,
  currencyExponent,
  currencyFacts,
  encodeJson,
  errConfig,
  errDecode,
  errInvalidRequest,
  errInvalidSignature,
  errInvalidState,
  errMissingSignature,
  errNotConfigured,
  errProvider,
  errStaleCallback,
  firstText as jsonFirstText,
  isObject,
  moneyDecimal,
  moneyFromDecimal,
  newCardToken,
  newInquiry,
  newWebhookEvent,
  optionBool,
  parseCurrency,
  pointer,
  redactedValue,
  redirect,
  requireProviderReference,
  simpleMethod,
  successful,
  text as jsonText,
  unixNow,
  type Capabilities,
  type Checkout,
  type CheckoutRequest,
  type CardToken,
  type ConfigKeys,
  type Ctx,
  type DriverConfig,
  type Gateway,
  type IncomingRequest,
  type Inquiry,
  type KeyStore,
  type Money,
  type OperationResult,
  type OperationStatus,
  type PaymentRef,
  type ProviderResponse,
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
  type WebhookKind,
} from '../gateway/index.js';
import { sha256Hex } from '../signature/index.js';

const live = 'https://api-m.paypal.com';
const sandbox = 'https://api-m.sandbox.paypal.com';

/** The signing algorithm PayPal names in `paypal-auth-algo`. */
export const authAlgo = 'SHA256withRSA';

/** The webhook id the Webhooks Simulator signs with. */
export const simulatorWebhookId = 'WEBHOOK_ID';

/** The default transmission-time window, in seconds (4 days: deliveries are retried for 3). */
export const defaultTolerance = 4n * 24n * 3600n;

/** The headers a PayPal webhook carries. */
export const headers = [
  'paypal-transmission-id',
  'paypal-transmission-time',
  'paypal-transmission-sig',
  'paypal-cert-url',
  'paypal-auth-algo',
] as const;

/** The currencies PayPal takes (BRL, CNY and MYR only for in-country accounts). */
export const currencies = [
  'AUD', 'BRL', 'CAD', 'CNY', 'CZK', 'DKK', 'EUR', 'HKD', 'HUF', 'ILS', 'JPY', 'MYR', 'MXN',
  'TWD', 'NZD', 'NOK', 'PHP', 'PLN', 'GBP', 'SGD', 'SEK', 'CHF', 'THB', 'USD',
];

// Currencies PayPal takes without decimals.
const zeroDigit = ['HUF', 'JPY', 'TWD'];

const base = (config: DriverConfig) => config.baseUrl(sandbox, live);

/**
 * A PayPal amount (`"20.73"`, `"500"` for zero-digit currencies) from egypay minor units;
 * invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit one.
 */
export function amountValue(money: Money): string {
  const code = money.currency;
  if (!currencies.includes(code)) {
    throw errInvalidRequest(`PayPal doesn't take ${code}; route it with a currency PayPal takes (USD, EUR, …)`);
  }
  if (zeroDigit.includes(code)) {
    const factor = 10n ** BigInt(currencyExponent(money.currency));
    if (money.minor % factor !== 0n) throw errInvalidRequest(`PayPal takes ${code} in whole units`);
    return (money.minor / factor).toString();
  }
  return moneyDecimal(money);
}

/** An egypay amount from PayPal's `{currency_code, value}`. */
export function moneyOf(value: unknown): Money | null {
  const code = jsonText(value, '/currency_code');
  if (code === undefined) return null;
  let currency: string;
  try {
    currency = parseCurrency(code);
  } catch {
    return null;
  }
  const amount = jsonText(value, '/value');
  if (amount === undefined) return null;
  try {
    return moneyFromDecimal(amount, currency);
  } catch {
    return null;
  }
}

function moneyAt(value: unknown, path: string): Money | null {
  const found = pointer(value, path);
  if (!found.found) return null;
  return moneyOf(found.value);
}

/** The CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it. */
export function crc32Of(body: Buffer | Uint8Array): number {
  return crc32(body) >>> 0;
}

/** The message PayPal signs: `{transmission_id}|{transmission_time}|{webhook_id}|{crc32}`. */
export function signedMessage(transmissionId: string, transmissionTime: string, webhookId: string, body: Buffer): string {
  return `${transmissionId}|${transmissionTime}|${webhookId}|${crc32Of(body)}`;
}

const isAlpha = (c: string) => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
const isDigit = (c: string) => c >= '0' && c <= '9';

/**
 * The certificate URL, rebuilt from its host and path, when it is on an allowed host and on
 * PayPal's certificate path (`https:` only, no port, no query); undefined otherwise: nothing is
 * fetched.
 */
export function trustedCertUrl(raw: string, hosts: string[]): string | undefined {
  // A query or a fragment, even empty, is refused.
  if (raw.includes('?') || raw.includes('#')) return undefined;
  const s = raw.trim();
  // Control characters make the URL invalid.
  for (const ch of s) {
    const code = ch.charCodeAt(0);
    if (code < 0x20 || code === 0x7f) return undefined;
  }
  // The scheme: a letter, then letters, digits, `+`, `-`, `.`, up to `:`.
  const colon = s.indexOf(':');
  if (colon <= 0 || !isAlpha(s[0]!)) return undefined;
  for (const c of s.slice(1, colon)) {
    if (!(isAlpha(c) || isDigit(c) || c === '+' || c === '-' || c === '.')) return undefined;
  }
  if (s.slice(0, colon).toLowerCase() !== 'https') return undefined;
  const rest = s.slice(colon + 1);
  // Without `//` there is no host (or the URL is opaque).
  if (!rest.startsWith('//')) return undefined;
  const afterSlashes = rest.slice(2);
  const slash = afterSlashes.indexOf('/');
  const authority = slash === -1 ? afterSlashes : afterSlashes.slice(0, slash);
  const path = slash === -1 ? '' : afterSlashes.slice(slash);
  if (authority.includes('@')) return undefined;
  let hostname: string;
  let port = '';
  if (authority.startsWith('[')) {
    const close = authority.indexOf(']');
    if (close === -1) return undefined;
    hostname = authority.slice(1, close);
    const after = authority.slice(close + 1);
    if (after !== '') {
      if (!after.startsWith(':')) return undefined;
      port = after.slice(1);
    }
  } else {
    const last = authority.lastIndexOf(':');
    if (last === -1) {
      hostname = authority;
    } else {
      hostname = authority.slice(0, last);
      port = authority.slice(last + 1);
    }
    // Escapes and characters a host can't hold make the URL invalid.
    if (!/^[A-Za-z0-9\-._~!$&'()*+,;=:]*$/.test(hostname)) return undefined;
  }
  if (!/^[0-9]*$/.test(port)) return undefined;
  // The default port is no port.
  if (port !== '' && port !== '443') return undefined;
  const host = hostname.toLowerCase();
  if (host === '') return undefined;
  if (!hosts.some((h) => h.toLowerCase() === host)) return undefined;
  const prefix = '/v1/notifications/certs/CERT-';
  if (!path.startsWith(prefix)) return undefined;
  const name = path.slice(prefix.length);
  if (name === '' || !/^[A-Za-z0-9_-]+$/.test(name)) return undefined;
  return 'https://' + host + path;
}

function certHosts(config: DriverConfig): string[] {
  const list = config.get('cert_hosts');
  if (list !== undefined) {
    const out: string[] = [];
    for (let h of list.split(',')) {
      h = h.trim().toLowerCase();
      if (h !== '') out.push(h);
    }
    return out;
  }
  return config.mode === 'live' ? ['api.paypal.com'] : ['api.sandbox.paypal.com'];
}

/** Standard base64 (padded); `\r` and `\n` are ignored. Undefined when malformed. */
function decodeBase64(value: string): Buffer | undefined {
  const s = value.replace(/[\r\n]/g, '');
  if (s.length % 4 !== 0) return undefined;
  if (!/^[A-Za-z0-9+/]*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(s)) return undefined;
  return Buffer.from(s, 'base64');
}

/** The certificate of PEM or DER bytes, when it holds an RSA key. */
function rsaCertificate(certificate: Buffer): X509Certificate | undefined {
  let der = certificate;
  const textForm = certificate.toString('latin1');
  if (textForm.startsWith('-----BEGIN')) {
    let body = '';
    let started = false;
    for (let line of textForm.split('\n')) {
      if (line.endsWith('\r')) line = line.slice(0, -1);
      if (!started) {
        started = line.startsWith('-----BEGIN CERTIFICATE');
        continue;
      }
      if (line.startsWith('-----END')) break;
      body += line;
    }
    const decoded = decodeBase64(body.trim());
    if (decoded === undefined) return undefined;
    der = decoded;
  }
  let cert: X509Certificate;
  try {
    cert = new X509Certificate(der);
  } catch {
    return undefined;
  }
  if (cert.publicKey.asymmetricKeyType !== 'rsa') return undefined;
  return cert;
}

/**
 * Verifies signature (base64) over message with the certificate's RSA key (PKCS#1 v1.5, SHA-256,
 * a 2048 to 8192-bit key).
 */
export function verifyRsa(certificate: Buffer, message: Buffer, signature: string): boolean {
  const cert = rsaCertificate(certificate);
  if (cert === undefined) return false;
  const bits = cert.publicKey.asymmetricKeyDetails?.modulusLength ?? 0;
  if (bits < 2048 || bits > 8192) return false;
  const decoded = decodeBase64(signature.trim());
  if (decoded === undefined || decoded.length !== Math.ceil(bits / 8)) return false;
  try {
    return rsaVerify('sha256', message, { key: cert.publicKey, padding: cryptoConstants.RSA_PKCS1_PADDING }, decoded);
  } catch {
    return false;
  }
}

/** The parts of a PayPal webhook signature, from its headers. */
export interface Transmission {
  id: string;
  time: string;
  signature: string;
  certUrl: string;
  algorithm: string;
}

/** Reads the headers of request; missing_signature when one is missing or empty. */
export function transmissionFromRequest(driver: string, request: IncomingRequest): Transmission {
  const values: string[] = [];
  for (const name of headers) {
    const v = request.header(name)?.trim();
    if (v === undefined || v === '') throw errMissingSignature(driver);
    values.push(v);
  }
  return { id: values[0]!, time: values[1]!, signature: values[2]!, certUrl: values[3]!, algorithm: values[4]! };
}

function daysFromCivil(y: number, m: number, d: number): number {
  y -= m <= 2 ? 1 : 0;
  const era = Math.floor(y / 400);
  const yoe = y - era * 400;
  const doy = Math.floor((153 * (m + (m > 2 ? -3 : 9)) + 2) / 5) + d - 1;
  const doe = yoe * 365 + Math.floor(yoe / 4) - Math.floor(yoe / 100) + doy;
  return era * 146097 + doe - 719468;
}

function daysIn(month: number, year: number): number {
  if (month === 2) return (year % 4 === 0 && year % 100 !== 0) || year % 400 === 0 ? 29 : 28;
  return [4, 6, 9, 11].includes(month) ? 30 : 31;
}

/** An RFC 3339 time in Unix seconds; undefined when it isn't one. */
function parseTime(value: string): number | undefined {
  const m = /^(\d{4})-(\d{2})-(\d{2})T(\d{1,2}):(\d{2}):(\d{2})(?:[.,]\d+)?(Z|[+-]\d{2}:\d{2})$/.exec(value);
  if (!m) return undefined;
  const [year, month, day, hour, minute, second] = m.slice(1, 7).map(Number) as [number, number, number, number, number, number];
  if (month < 1 || month > 12 || day < 1 || day > daysIn(month, year)) return undefined;
  if (hour >= 24 || minute >= 60 || second >= 60) return undefined;
  let offset = 0;
  const zone = m[7]!;
  if (zone !== 'Z') {
    const zh = Number(zone.slice(1, 3));
    const zm = Number(zone.slice(4, 6));
    if (zh > 24 || zm > 60) return undefined;
    offset = (zh * 3600 + zm * 60) * (zone[0] === '-' ? -1 : 1);
  }
  return daysFromCivil(year, month, day) * 86400 + hour * 3600 + minute * 60 + second - offset;
}

/**
 * Checks a delivery's headers, fetches the certificate through keys (only from an allowed URL)
 * and verifies the signature over the raw body at now (Unix seconds): missing_signature,
 * invalid_signature, stale_callback, and the key store's error when the certificate can't be
 * fetched.
 */
export async function verifyTransmission(
  ctx: Ctx,
  config: DriverConfig,
  request: IncomingRequest,
  keys: KeyStore,
  now: number,
): Promise<void> {
  const driver = config.name;
  const transmission = transmissionFromRequest(driver, request);
  if (transmission.algorithm !== authAlgo) throw errInvalidSignature(driver);
  const webhookId = config.get('webhook_id');
  if (webhookId === undefined) throw errNotConfigured(driver, 'webhook_id');
  let window = defaultTolerance;
  const tolerance = config.get('webhook_tolerance');
  if (tolerance !== undefined && /^[0-9]+$/.test(tolerance) && BigInt(tolerance) < 2n ** 64n) {
    window = BigInt(tolerance);
  }
  const sent = parseTime(transmission.time);
  if (sent === undefined) throw errInvalidSignature(driver);
  if (window > 0n && BigInt(Math.abs(now - sent)) > window) throw errStaleCallback(config.driver);
  if (config.get('verify') === 'postback') {
    return postback(ctx, config, request, transmission, webhookId);
  }
  const certUrl = trustedCertUrl(transmission.certUrl, certHosts(config));
  if (certUrl === undefined) throw errInvalidSignature(driver);
  const certificate = await keys.fetch(ctx, driver, certUrl);
  const ids = [webhookId];
  if (config.mode === 'sandbox') {
    const v = config.get('accept_simulator');
    if (v === 'true' || v === '1') ids.push(simulatorWebhookId);
  }
  for (const id of ids) {
    const message = signedMessage(transmission.id, transmission.time, id, request.body);
    if (verifyRsa(certificate, Buffer.from(message, 'utf8'), transmission.signature)) return;
  }
  throw errInvalidSignature(driver);
}

const utf8Strict = new TextDecoder('utf-8', { fatal: true });

/** Asks PayPal's verify API, with the raw body spliced in as it was received. */
async function postback(ctx: Ctx, config: DriverConfig, request: IncomingRequest, t: Transmission, webhookId: string): Promise<void> {
  let source: string;
  try {
    source = utf8Strict.decode(request.body);
    JSON.parse(source);
  } catch {
    throw errInvalidSignature(config.name);
  }
  const field = (value: string) => encodeJson(value);
  const body =
    `{"auth_algo":${field(t.algorithm)},"cert_url":${field(t.certUrl)},"transmission_id":${field(t.id)},` +
    `"transmission_sig":${field(t.signature)},"transmission_time":${field(t.time)},"webhook_id":${field(webhookId)},` +
    `"webhook_event":${source}}`;
  const response = await call(ctx, config, (http, token) =>
    http.postRawJson(
      ctx,
      base(config) + '/v1/notifications/verify-webhook-signature',
      [{ name: 'Authorization', value: 'Bearer ' + token }],
      body,
      true,
    ),
  );
  if (jsonText(response.body, '/verification_status') === 'SUCCESS') return;
  throw errInvalidSignature(config.name);
}

// Cached OAuth tokens, by base URL, client id and a hash of the secret.
const tokens = new Map<string, { token: string; expires: number }>();

function errorFields(body: unknown): [string, string] {
  const code = jsonFirstText(body, '/details/0/issue', '/name', '/error') ?? '';
  const message = jsonFirstText(body, '/details/0/description', '/message', '/error_description') ?? '';
  return [code, message];
}

/** The issue code of a PayPal error response. */
function issue(response: ProviderResponse): string {
  return jsonFirstText(response.body, '/details/0/issue', '/name') ?? '';
}

const text = (value: unknown, path: string): string | null => jsonText(value, path) ?? null;
const textOr = (value: unknown, path: string): string => jsonText(value, path) ?? '';
const firstText = (value: unknown, ...paths: string[]): string | null => jsonFirstText(value, ...paths) ?? null;

function links(value: unknown): unknown[] {
  if (!isObject(value)) return [];
  const list = value.links;
  return Array.isArray(list) ? list : [];
}

function payerAction(order: unknown): string | undefined {
  for (const link of links(order)) {
    const rel = textOr(link, '/rel');
    if (rel === 'payer-action' || rel === 'approve') return jsonText(link, '/href');
  }
  return undefined;
}

/** The status of an order (with its first capture, when there is one). */
export function orderStatus(order: unknown): Status {
  const capture = pointer(order, '/purchase_units/0/payments/captures/0');
  if (capture.found) return captureStatus(textOr(capture.value, '/status'));
  if (textOr(order, '/status') === 'VOIDED') return 'cancelled';
  return 'pending';
}

/** The status of a capture. */
export function captureStatus(status: string): Status {
  switch (status) {
    case 'COMPLETED':
      return 'paid';
    case 'DECLINED':
    case 'FAILED':
      return 'failed';
    case 'PARTIALLY_REFUNDED':
      return 'partially_refunded';
    case 'REFUNDED':
      return 'refunded';
  }
  return 'pending';
}

/** An int64 option, when it is one. */
function intOption(config: DriverConfig, key: string): number | undefined {
  const v = config.get(key);
  if (v === undefined || !/^[+-]?[0-9]+$/.test(v)) return undefined;
  const n = BigInt(v);
  if (n > 2n ** 63n - 1n || n < -(2n ** 63n)) return undefined;
  return Number(n);
}

/** An inquiry from an order. */
function readOrder(ctx: Ctx, config: DriverConfig, order: unknown, payment: PaymentRef): Inquiry {
  const statusName = textOr(order, '/status');
  const captureFound = pointer(order, '/purchase_units/0/payments/captures/0');
  const hasCapture = captureFound.found;
  const capture = captureFound.value;
  let status = orderStatus(order);
  let raw = statusName;
  if (hasCapture) {
    raw = statusName + ':' + textOr(capture, '/status');
    const reason = jsonText(capture, '/status_details/reason');
    if (reason !== undefined) raw += ':' + reason;
  }
  // An order nobody approved in time is expired.
  if (!hasCapture && (statusName === 'CREATED' || statusName === 'PAYER_ACTION_REQUIRED' || statusName === 'SAVED')) {
    const created = jsonText(order, '/create_time');
    if (created !== undefined) {
      const t = parseTime(created);
      if (t !== undefined) {
        const limit = intOption(config, 'expires_in') ?? 3 * 3600;
        if (unixNow(ctx) - t > limit) status = 'expired';
      }
    }
  }
  const inquiry = newInquiry(status, raw);
  inquiry.reference = text(order, '/purchase_units/0/custom_id') ?? payment.reference;
  inquiry.provider_reference = text(order, '/id');
  inquiry.method = simpleMethod('paypal');
  if (statusName === 'APPROVED' && !hasCapture) inquiry.completion = 'capture';
  if (hasCapture) {
    inquiry.transaction_id = text(capture, '/id');
    if (status === 'paid' || status === 'partially_refunded' || status === 'refunded') {
      inquiry.amount = moneyAt(capture, '/amount');
      inquiry.settled = moneyAt(capture, '/seller_receivable_breakdown/net_amount');
    }
    if (status === 'partially_refunded' || status === 'refunded') {
      let refunded = 0n;
      const list = pointer(order, '/purchase_units/0/payments/refunds');
      if (list.found && Array.isArray(list.value)) {
        for (const r of list.value) {
          if (textOr(r, '/status') !== 'COMPLETED') continue;
          const m = moneyAt(r, '/amount');
          if (m !== null) refunded += m.minor;
        }
      }
      if (inquiry.amount !== null && refunded > 0n) {
        inquiry.refunded = { minor: refunded, currency: inquiry.amount.currency };
      }
    }
  }
  inquiry.payer_country = firstText(order, '/payer/address/country_code', '/payment_source/paypal/address/country_code');
  const vault = pointer(order, '/payment_source/paypal/attributes/vault');
  if (vault.found && textOr(vault.value, '/status') === 'VAULTED') {
    const id = jsonText(vault.value, '/id');
    if (id !== undefined) {
      inquiry.card = newCardToken(id, { kind: 'paypal', provider_customer: text(vault.value, '/customer/id') });
    }
  }
  inquiry.raw = new Http(config).redact(order);
  return inquiry;
}

/** A bearer token, from the cache unless fresh. */
async function token(ctx: Ctx, config: DriverConfig, fresh: boolean): Promise<string> {
  const clientId = config.secret('client_id');
  const secret = config.secret('client_secret');
  // Client ids aren't secret: the cache is keyed by the secret too.
  const key = base(config) + '|' + clientId + '|' + sha256Hex(secret);
  const now = unixNow(ctx);
  if (!fresh) {
    const cached = tokens.get(key);
    if (cached !== undefined && cached.expires > now) return cached.token;
  }
  const basic = Buffer.from(clientId + ':' + secret, 'utf8').toString('base64');
  const http = new Http(config);
  let response = await http.postForm(
    ctx,
    base(config) + '/v1/oauth2/token',
    [{ name: 'Authorization', value: 'Basic ' + basic }],
    [{ name: 'grant_type', value: 'client_credentials' }],
  );
  if (response.status === 401) {
    throw errNotConfigured(config.name, 'valid client_id/client_secret (PayPal refused them)');
  }
  response = http.ensure(response, errorFields);
  const access = jsonText(response.body, '/access_token');
  if (access === undefined) throw errDecode(config.name, 'no access token');
  let lifetime = 3600;
  const expires = pointer(response.body, '/expires_in');
  if (expires.found && expires.value instanceof JsonNumber && /^[+-]?[0-9]+$/.test(expires.value.text)) {
    const n = BigInt(expires.value.text);
    if (n <= 2n ** 63n - 1n && n >= -(2n ** 63n)) lifetime = Number(n);
  }
  tokens.set(key, { token: access, expires: now + Math.max(lifetime - 300, 60) });
  return access;
}

/** Sends a request with a bearer token; a 401 refreshes the token and retries once. */
async function call(
  ctx: Ctx,
  config: DriverConfig,
  send: (http: Http, token: string) => Promise<ProviderResponse>,
): Promise<ProviderResponse> {
  let t = await token(ctx, config, false);
  const response = await send(new Http(config), t);
  if (response.status !== 401) return response;
  t = await token(ctx, config, true);
  return send(new Http(config), t);
}

async function getOrder(ctx: Ctx, config: DriverConfig, id: string): Promise<unknown> {
  const url = base(config) + '/v2/checkout/orders/' + id;
  const response = await call(ctx, config, (http, t) => http.get(ctx, url, [{ name: 'Authorization', value: 'Bearer ' + t }]));
  return new Http(config).ensure(response, errorFields).body;
}

function post(ctx: Ctx, config: DriverConfig, path: string, body: unknown, requestId: string): Promise<ProviderResponse> {
  const url = base(config) + path;
  return call(ctx, config, (http, t) =>
    http.postJson(
      ctx,
      url,
      [
        { name: 'Authorization', value: 'Bearer ' + t },
        { name: 'PayPal-Request-Id', value: requestId },
        { name: 'Prefer', value: 'return=representation' },
      ],
      body,
    ),
  );
}

const truncate = (s: string, n: number) => Array.from(s).slice(0, n).join('');

function orderBody(config: DriverConfig, request: CheckoutRequest): Record<string, unknown> {
  const value = amountValue(request.amount);
  const unit: Record<string, unknown> = {
    reference_id: 'default',
    custom_id: request.reference,
    invoice_id: request.reference,
    amount: { currency_code: request.amount.currency, value },
  };
  if (request.description !== null) unit.description = truncate(request.description, 127);
  const experience: Record<string, unknown> = {
    user_action: 'PAY_NOW',
    shipping_preference: 'NO_SHIPPING',
    locale: request.language === 'ar' ? 'ar-EG' : 'en-US',
  };
  if (request.return_url !== null) {
    const u = request.return_url;
    const separator = u.includes('?') ? '&' : '?';
    experience.return_url = u;
    experience.cancel_url = u + separator + 'cancelled=1';
  }
  const brand = config.get('brand_name');
  if (brand !== undefined) experience.brand_name = truncate(brand, 127);
  const paypal: Record<string, unknown> = { experience_context: experience };
  const vault = config.get('vault');
  if (optionBool(request, 'save_card') && (vault === 'true' || vault === '1')) {
    const attributes: Record<string, unknown> = {
      vault: {
        store_in_vault: 'ON_SUCCESS',
        usage_type: 'MERCHANT',
        customer_type: 'CONSUMER',
        permit_multiple_payment_tokens: false,
      },
    };
    const customer = request.options.provider_customer;
    if (typeof customer === 'string') attributes.customer = { id: customer };
    paypal.attributes = attributes;
  }
  return {
    intent: 'CAPTURE',
    purchase_units: [unit],
    payment_source: { paypal },
  };
}

/** The capture id in a refund's `up` link. */
function captureOfRefund(resource: unknown): string | null {
  for (const link of links(resource)) {
    if (textOr(link, '/rel') !== 'up') continue;
    const href = jsonText(link, '/href');
    if (href === undefined) continue;
    const parts = href.split('/captures/');
    if (parts.length > 1) return parts[1]!.replace(/\/+$/, '');
  }
  return null;
}

/** Normalises a verified event. */
function parseEvent(config: DriverConfig, event: unknown): WebhookEvent {
  const id = textOr(event, '/id');
  const kindName = textOr(event, '/event_type');
  const resource = pointer(event, '/resource').value;
  let kind: WebhookKind = 'payment';
  let status: Status = 'pending';
  if (kindName === 'PAYMENT.CAPTURE.COMPLETED') {
    status = 'paid';
  } else if (kindName === 'PAYMENT.CAPTURE.DECLINED' || kindName === 'PAYMENT.CAPTURE.DENIED') {
    status = 'failed';
  } else if (kindName === 'PAYMENT.CAPTURE.REFUNDED') {
    kind = 'refund';
    status = 'partially_refunded';
  } else if (kindName === 'PAYMENT.REFUND.PENDING' || kindName === 'PAYMENT.REFUND.FAILED') {
    kind = 'refund';
    status = 'paid';
  } else if (kindName === 'PAYMENT.CAPTURE.REVERSED' || kindName.startsWith('CUSTOMER.DISPUTE.')) {
    kind = 'dispute';
    status = 'paid';
  }
  // CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest are pending.
  const parsed = newWebhookEvent(config.name, status, kindName, 'paypal:' + id);
  parsed.kind = kind;
  if (kindName === 'CHECKOUT.ORDER.APPROVED') {
    parsed.provider_reference = text(resource, '/id');
    parsed.reference = text(resource, '/purchase_units/0/custom_id');
    parsed.completion = 'capture';
    parsed.payer_country = text(resource, '/payer/address/country_code');
  } else if (kindName === 'PAYMENT.CAPTURE.REVERSED') {
    // A reversal's resource is a refund (PayPal took the money back), like a refund's.
    parsed.transaction_id = captureOfRefund(resource);
    parsed.reference = text(resource, '/custom_id');
    parsed.dispute = {
      id: textOr(resource, '/id'),
      state: 'reversed',
      reason: firstText(resource, '/status_details/reason', '/note_to_payer'),
    };
    parsed.amount = moneyAt(resource, '/amount');
  } else if (kindName.startsWith('CUSTOMER.DISPUTE.')) {
    parsed.transaction_id = text(resource, '/disputed_transactions/0/seller_transaction_id');
    parsed.dispute = { id: textOr(resource, '/dispute_id'), state: textOr(resource, '/status'), reason: text(resource, '/reason') };
  } else if (kind === 'refund') {
    parsed.transaction_id = captureOfRefund(resource);
    parsed.reference = text(resource, '/custom_id');
    parsed.amount = moneyAt(resource, '/amount');
  } else if (kindName.startsWith('PAYMENT.CAPTURE.')) {
    parsed.transaction_id = text(resource, '/id');
    parsed.provider_reference = text(resource, '/supplementary_data/related_ids/order_id');
    parsed.reference = text(resource, '/custom_id');
    if (status === 'paid') parsed.amount = moneyAt(resource, '/amount');
  }
  parsed.method = simpleMethod('paypal');
  parsed.raw = redactedValue(event, config.secretValues());
  return parsed;
}

/** The PayPal driver. */
export class PaypalGateway extends BaseGateway {
  constructor() {
    super('paypal');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['client_id', 'client_secret'],
      options: [
        'webhook_id', 'base_url', 'verify', 'cert_hosts', 'webhook_tolerance',
        'accept_simulator', 'brand_name', 'expires_in', 'vault', 'account_country',
      ],
      required: ['client_id', 'client_secret', 'webhook_id'],
    };
  }

  capabilities(): Capabilities {
    const facts = currencyFacts(...currencies);
    facts.granularity.HUF = 100n;
    facts.granularity.TWD = 100n;
    return {
      operations: ['checkout', 'inquire', 'refund', 'complete', 'webhook', 'return', 'charge_saved_card'],
      methods: ['paypal'],
      signature_covers_outcome: true,
      signed_timestamp: true,
      partial_refunds: true,
      currencies: facts,
    };
  }

  /** Creates an order and returns its approval link. */
  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const body = orderBody(config, request);
    const http = new Http(config);
    let response = await post(ctx, config, '/v2/checkout/orders', body, 'egypay:' + request.reference + ':create');
    if (issue(response) === 'DUPLICATE_INVOICE_ID') {
      // An order for this reference may already exist: in doubt, never fail over.
      throw errProvider(config.name, 409, 'DUPLICATE_INVOICE_ID', 'PayPal already has an order for this reference');
    }
    response = http.ensure(response, errorFields);
    const order = response.body;
    const id = jsonText(order, '/id');
    if (id === undefined) throw errDecode(config.name, 'no order id');
    const url = payerAction(order);
    if (url === undefined) throw errDecode(config.name, 'no payer-action link');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: id,
      status: 'pending',
      action: redirect(url),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(order),
    };
  }

  /** Reads the order. */
  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const id = requireProviderReference(payment, config.name);
    const order = await getOrder(ctx, config, id);
    return readOrder(ctx, config, order, payment);
  }

  /** Captures the approved order (idempotent through its request id). */
  override async complete(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const id = requireProviderReference(payment, config.name);
    const response = await post(ctx, config, '/v2/checkout/orders/' + id + '/capture', {}, 'egypay:' + payment.reference + ':complete');
    if (successful(response)) return readOrder(ctx, config, response.body, payment);
    const code = issue(response);
    switch (code) {
      // Already captured (by an earlier call), or not approved yet: what the order says.
      case 'ORDER_ALREADY_CAPTURED':
      case 'ORDER_NOT_APPROVED':
      case 'PAYER_ACTION_REQUIRED':
      case 'INSTRUMENT_DECLINED':
        return this.inquire(ctx, config, payment);
      case 'TRANSACTION_REFUSED':
      case 'MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED': {
        const inquiry = newInquiry('failed', code);
        inquiry.provider_reference = id;
        inquiry.raw = new Http(config).redact(response.body);
        return inquiry;
      }
      // Another request is completing it: in doubt, retried with the same request id.
      case 'PREVIOUS_REQUEST_IN_PROGRESS':
      case 'ORDER_COMPLETION_IN_PROGRESS':
      case 'RESOURCE_CONFLICT':
        throw errProvider(config.name, 409, code, 'PayPal is still completing this order');
    }
    throw new Http(config).providerError(response, errorFields);
  }

  /** Refunds part or all of the order's capture. */
  override async refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    let capture: string;
    if (payment.transaction_id !== null && payment.transaction_id !== '') {
      capture = payment.transaction_id;
    } else {
      const inquiry = await this.inquire(ctx, config, payment);
      if (inquiry.transaction_id === null) throw errInvalidState(payment.reference, 'not captured', 'refunded');
      capture = inquiry.transaction_id;
    }
    const value = amountValue(request.amount);
    const body: Record<string, unknown> = {
      amount: { currency_code: request.amount.currency, value },
      invoice_id: request.refund_reference,
    };
    if (request.reason !== null) body.note_to_payer = truncate(request.reason, 255);
    const http = new Http(config);
    let response = await post(ctx, config, '/v2/payments/captures/' + capture + '/refund', body, 'egypay:' + request.refund_reference + ':refund');
    response = http.ensure(response, errorFields);
    let status: OperationStatus = 'pending';
    switch (textOr(response.body, '/status')) {
      case 'COMPLETED':
        status = 'succeeded';
        break;
      case 'FAILED':
      case 'CANCELLED':
        status = 'failed';
        break;
    }
    return { status, provider_id: text(response.body, '/id'), amount: request.amount, raw: http.redact(response.body) };
  }

  /** Charges a vaulted PayPal wallet with a new order. */
  override async chargeSaved(ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken): Promise<Checkout> {
    const value = amountValue(request.amount);
    const body: Record<string, unknown> = {
      intent: 'CAPTURE',
      purchase_units: [
        {
          reference_id: 'default',
          custom_id: request.reference,
          invoice_id: request.reference,
          amount: { currency_code: request.amount.currency, value },
        },
      ],
      payment_source: { paypal: { vault_id: card.token } },
    };
    const http = new Http(config);
    let response = await post(ctx, config, '/v2/checkout/orders', body, 'egypay:' + request.reference + ':create');
    response = http.ensure(response, errorFields);
    const order = response.body;
    const id = jsonText(order, '/id');
    if (id === undefined) throw errDecode(config.name, 'no order id');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: id,
      status: orderStatus(order),
      action: awaitApproval('paypal', null),
      amount: request.amount,
      raw_request: http.redact(body),
      raw_response: http.redact(order),
    };
  }

  /** Refuses: verification needs the signing certificate, so only verifyWebhook verifies. */
  async parseWebhook(_ctx: Ctx, config: DriverConfig, _request: IncomingRequest): Promise<WebhookEvent> {
    throw errConfig(`${config.name}: PayPal webhooks are verified asynchronously`);
  }

  /** Verifies a delivery against PayPal's signing certificate and normalises it. */
  async verifyWebhook(ctx: Ctx, config: DriverConfig, request: IncomingRequest, keys: KeyStore): Promise<WebhookEvent> {
    await verifyTransmission(ctx, config, request, keys, unixNow(ctx));
    const event = request.json(config.name);
    const parsed = parseEvent(config, event);
    const v = request.header(headers[1]);
    if (v !== undefined) {
      const t = parseTime(v.trim());
      if (t !== undefined) parsed.signed_at = BigInt(t);
    }
    return parsed;
  }

  /** Every PayPal transmission header is present. */
  override claimsWebhook(request: IncomingRequest): boolean {
    return headers.every((name) => request.header(name) !== undefined);
  }

  override webhookTolerance(): bigint {
    return defaultTolerance;
  }

  /** Reads the order id: PayPal returns `?token=<order id>&PayerID=…`, unsigned. */
  override async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    const id = request.fields().get('token');
    return { reference: null, provider_reference: id !== undefined && id !== '' ? id : null, verified: false };
  }
}

export const constructors: Record<string, () => Gateway> = {
  paypal: () => new PaypalGateway(),
};
