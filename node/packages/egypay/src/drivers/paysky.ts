/**
 * PaySky OMNI: the PayForm Plus lightbox (there is no server-side create call), signed server
 * notifications and the FilterTransactions data service.
 *
 * Credentials: `secret_key` (hex). Options: `merchant_id`, `terminal_id`, `script_url`,
 * `inquiry_url`.
 *
 * The notification signature covers the amount, currency, merchant and terminal but not the
 * outcome (`ActionCode`) or your reference, so the capabilities say the signature does not cover
 * the outcome and the webhook pipeline confirms with an inquiry before settling. PaySky has no
 * public refund or void API.
 */
import {
  BaseGateway,
  Http,
  card,
  currencyFacts,
  currencyFromNumeric,
  errConfig,
  errInvalidSignature,
  errMissingSignature,
  firstText as jsonFirstText,
  lightbox,
  newInquiry,
  newWebhookEvent,
  now,
  otherMethod,
  parseCurrency,
  pointer,
  redactedValue,
  simpleMethod,
  sortedKeys,
  text as jsonText,
  valueText,
  wallet,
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
  type JsonObject,
  type Method,
  type PaymentRef,
  type Status,
  type WebhookAck,
  type WebhookEvent,
  type WebhookKind,
} from '../gateway/index.js';
import { hexEq, hmacSha256 } from '../signature/index.js';

/** The fields a server notification's `SecureHash` covers. */
export const notificationFields = ['Amount', 'Currency', 'DateTimeLocalTrxn', 'MerchantId', 'TerminalId'];

/**
 * `UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))` with the fields sorted by name.
 * A secret that isn't hex is a config error.
 */
export function secureHash(secretHex: string, fields: Record<string, string>): string {
  const trimmed = secretHex.trim();
  if (trimmed.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(trimmed)) {
    throw errConfig('the PaySky secret_key must be hex');
  }
  const key = Buffer.from(trimmed, 'hex');
  const message = sortedKeys(fields)
    .map((name) => name + '=' + fields[name])
    .join('&');
  return hmacSha256(key, message).toString('hex').toUpperCase();
}

function scriptUrl(config: DriverConfig): string {
  const v = config.get('script_url');
  if (v !== undefined) return v;
  if (config.mode === 'live') return 'https://cube.paysky.io:6006/js/LightBox.js';
  return 'https://grey.paysky.io:9006/invchost/JS/LightBox.js';
}

function inquiryUrl(config: DriverConfig): string {
  const v = config.get('inquiry_url');
  if (v !== undefined) return v;
  if (config.mode === 'live') return 'https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions';
  return 'https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions';
}

function currencyOf(code: string | undefined): Currency {
  if (code === undefined) return 'EGP';
  if (/^[0-9]+$/.test(code) && BigInt(code) <= 65535n) {
    const c = currencyFromNumeric(Number(code));
    if (c !== undefined) return c;
  }
  try {
    return parseCurrency(code);
  } catch {
    return 'EGP';
  }
}

function methodOf(paidThrough: string): Method {
  const lower = paidThrough.toLowerCase();
  switch (lower) {
    case 'card':
      return card;
    case 'tahweel':
    case 'wallet':
      return wallet('any');
    case 'mvisa':
    case 'qr':
      return simpleMethod('meeza');
  }
  return otherMethod(lower);
}

function messageField(body: unknown): [string, string] {
  return ['', jsonFirstText(body, '/Message') ?? ''];
}

function firstNonEmpty(fields: Map<string, string>, ...keys: string[]): string | null {
  for (const key of keys) {
    const v = fields.get(key);
    if (v !== undefined && v !== '' && v !== 'null') return v;
  }
  return null;
}

/** A base-10 signed 64-bit integer (Go's strconv.ParseInt). */
function parseI64(s: string): bigint | undefined {
  if (!/^[+-]?[0-9]+$/.test(s)) return undefined;
  const n = BigInt(s);
  if (n > 2n ** 63n - 1n || n < -(2n ** 63n)) return undefined;
  return n;
}

const pad = (n: number) => String(n).padStart(2, '0');

/** The PaySky driver. */
export class PayskyGateway extends BaseGateway {
  constructor() {
    super('paysky');
  }

  configKeys(): ConfigKeys {
    return {
      secrets: ['secret_key'],
      options: ['merchant_id', 'terminal_id', 'script_url', 'inquiry_url'],
      required: ['secret_key', 'merchant_id', 'terminal_id'],
    };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'webhook'],
      methods: ['card', 'wallet', 'meeza'],
      signature_covers_outcome: false,
      signed_timestamp: false,
      partial_refunds: false,
      currencies: currencyFacts(),
    };
  }

  async checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    const secret = config.secret('secret_key');
    const merchant = config.require('merchant_id');
    const terminal = config.require('terminal_id');
    const t = now(ctx);
    const when =
      `${t.getUTCFullYear()}${pad(t.getUTCMonth() + 1)}${pad(t.getUTCDate())}` + `${pad(t.getUTCHours())}${pad(t.getUTCMinutes())}`;
    const amount = request.amount.minor.toString();
    const hash = secureHash(secret, {
      Amount: amount,
      DateTimeLocalTrxn: when,
      MerchantId: merchant,
      MerchantReference: request.reference,
      TerminalId: terminal,
    });
    const params: JsonObject = {
      MID: merchant,
      TID: terminal,
      AmountTrxn: amount,
      MerchantReference: request.reference,
      TrxDateTime: when,
      SecureHash: hash,
    };
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: null,
      status: 'pending',
      action: lightbox(scriptUrl(config), params),
      amount: request.amount,
      raw_request: redactedValue({ ...params }, config.secretValues()),
      raw_response: null,
    };
  }

  async inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    const secret = config.secret('secret_key');
    const merchant = config.require('merchant_id');
    const terminal = config.require('terminal_id');
    const t = now(ctx);
    const when =
      `${pad(t.getUTCFullYear() % 100)}${pad(t.getUTCMonth() + 1)}${pad(t.getUTCDate())}` +
      `${pad(t.getUTCHours())}${pad(t.getUTCMinutes())}${pad(t.getUTCSeconds())}`;
    const hash = secureHash(secret, { DateTimeLocalTrxn: when, MerchantId: merchant, TerminalId: terminal });
    const body = {
      MerchantReference: payment.reference,
      TerminalId: terminal,
      MerchantId: merchant,
      DisplayLength: '10',
      DisplayStart: '0',
      DateTimeLocalTrxn: when,
      SecureHash: hash,
    };
    const http = new Http(config);
    const response = http.ensure(await http.postJsonReadOnly(ctx, inquiryUrl(config), [], body), messageField);
    const success = pointer(response.body, '/Success');
    if (success.found && success.value === false) throw http.providerError(response, messageField);
    const transactions: unknown[] = [];
    const days = pointer(response.body, '/Transactions');
    if (days.found && Array.isArray(days.value)) {
      for (const day of days.value) {
        let entries: unknown[] = [day];
        const inner = pointer(day, '/DateTransactions');
        if (inner.found && Array.isArray(inner.value)) entries = inner.value;
        for (const entry of entries) {
          if (jsonText(entry, '/MerchantReference') === payment.reference) transactions.push(entry);
        }
      }
    }
    let chosen: unknown;
    let found = false;
    for (const entry of transactions) {
      const s = jsonText(entry, '/Status');
      if (s !== undefined && s.toLowerCase() === 'approved') {
        chosen = entry;
        found = true;
        break;
      }
    }
    if (!found && transactions.length > 0) {
      chosen = transactions[0];
      found = true;
    }
    let inquiry: Inquiry;
    if (found) {
      const statusText = jsonText(chosen, '/Status') ?? '';
      const kind = (jsonText(chosen, '/TransType') ?? '').toLowerCase();
      let status: Status;
      if (statusText.toLowerCase() !== 'approved') status = 'failed';
      else if (kind.includes('refund')) status = 'refunded';
      else if (kind.includes('void') || kind.includes('reverse')) status = 'voided';
      else status = 'paid';
      inquiry = newInquiry(status, statusText + ':' + kind);
      const amount = jsonText(chosen, '/Amnt');
      if (amount !== undefined) {
        const minor = parseI64(amount);
        if (minor !== undefined) inquiry.amount = { minor, currency: currencyOf(jsonText(chosen, '/Currency')) };
      }
      inquiry.transaction_id = jsonFirstText(chosen, '/RRN', '/ReceiptNo', '/STAN') ?? null;
    } else {
      inquiry = newInquiry('pending', 'not_found');
    }
    inquiry.reference = payment.reference;
    inquiry.raw = http.redact(response.body);
    return inquiry;
  }

  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const secret = config.secret('secret_key');
    const fields = request.fields();
    const received = fields.get('SecureHash');
    if (received === undefined || received === '') throw errMissingSignature(config.name);
    const signedFields: Record<string, string> = {};
    for (const key of notificationFields) signedFields[key] = fields.get(key) ?? '';
    const expected = secureHash(secret, signedFields);
    if (!hexEq(expected, received)) throw errInvalidSignature(config.name);
    // A valid notification for another merchant or terminal is not ours.
    const mid = config.get('merchant_id');
    if (mid !== undefined) {
      const got = fields.get('MerchantId');
      if (got !== undefined && got !== mid) throw errInvalidSignature(config.name);
    }
    const tid = config.get('terminal_id');
    if (tid !== undefined) {
      const got = fields.get('TerminalId');
      if (got !== undefined && got !== tid) throw errInvalidSignature(config.name);
    }
    const action = fields.get('ActionCode') ?? '';
    const txnType = fields.get('TxnType') ?? '1';
    let kind: WebhookKind = 'payment';
    let status: Status = 'failed';
    if (action === '00') {
      switch (txnType) {
        case '2':
          kind = 'refund';
          status = 'refunded';
          break;
        case '3':
          kind = 'void';
          status = 'voided';
          break;
        case '4':
          kind = 'void';
          status = 'paid';
          break;
        default:
          kind = 'payment';
          status = 'paid';
      }
    }
    const system = firstNonEmpty(fields, 'SystemReference', 'NetworkReference') ?? '';
    const event = newWebhookEvent(
      config.name,
      status,
      action + ':' + txnType,
      `${system}:${fields.get('DateTimeLocalTrxn') ?? ''}:${txnType}:${action}`,
    );
    event.kind = kind;
    event.reference = firstNonEmpty(fields, 'MerchantReference');
    event.transaction_id = system === '' ? null : system;
    const amount = fields.get('Amount');
    if (amount !== undefined) {
      const minor = parseI64(amount);
      if (minor !== undefined) event.amount = { minor, currency: currencyOf(fields.get('Currency')) };
    }
    const paid = fields.get('PaidThrough');
    if (paid !== undefined) event.method = methodOf(paid);
    event.raw = redactedValue(Object.fromEntries(fields), config.secretValues());
    return event;
  }

  override webhookAck(): WebhookAck {
    return { status: 200, contentType: 'application/json', body: '{"Message":"Success","Success":true}' };
  }
}

/**
 * The notification fields a test or a replay tool signs, as a JSON object with its `SecureHash`.
 */
export function signedNotification(secretHex: string, fields: [string, string][]): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const [k, v] of fields) out[k] = v;
  const signedFields: Record<string, string> = {};
  for (const key of notificationFields) signedFields[key] = key in out ? valueText(out[key]) : '';
  out.SecureHash = secureHash(secretHex, signedFields);
  return out;
}

export const constructors: Record<string, () => Gateway> = {
  paysky: () => new PayskyGateway(),
};
