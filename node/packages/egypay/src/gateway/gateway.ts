import type { Action, CheckoutRequest, Checkout } from './checkout.js';
import { randomToken } from './checkout.js';
import type { ConfigKeys, DriverConfig } from './config.js';
import type { Ctx } from './ctx.js';
import { errDecode, errInvalidRequest, errUnsupported, Operation } from './errors.js';
import { parseForm, type QueryPair } from './form.js';
import { decodeJson, isObject, valueText, type Json } from './json.js';
import type { KeyStore } from './keys.js';
import type { Method } from './method.js';
import type { Money } from './money.js';
import type { Status } from './status.js';

/** What a provider documents about currencies. */
export interface CurrencyFacts {
  /** Currencies it takes (null: not stated). */
  currencies: string[] | null;
  /** Documented minimum charge per currency, in minor units. */
  minimums: Record<string, bigint>;
  /** Amounts must be a multiple of the step (minor units). */
  granularity: Record<string, bigint>;
  /** Methods restricted to some currencies. */
  method_currencies: Record<string, string[]>;
}

/** Currency facts listing these currencies (none: not stated, `currencies` null). */
export function currencyFacts(...currencies: string[]): CurrencyFacts {
  return { currencies: currencies.length === 0 ? null : currencies, minimums: {}, granularity: {}, method_currencies: {} };
}

/** What a driver can do. */
export interface Capabilities {
  /** Operations with a provider API. */
  operations: Operation[];
  /** Methods the provider offers (kinds). */
  methods: string[];
  /** The webhook signature covers status and amount; when false an inquiry decides. */
  signature_covers_outcome: boolean;
  /** Webhooks carry a signed timestamp checked against the tolerance. */
  signed_timestamp: boolean;
  partial_refunds: boolean;
  currencies: CurrencyFacts;
}

export function supports(c: Capabilities, op: Operation): boolean {
  return c.operations.includes(op);
}

/** An existing payment, for inquiries, refunds and voids. */
export interface PaymentRef {
  reference: string;
  provider_reference: string | null;
  transaction_id: string | null;
  amount: Money;
  /** The customer the card should be saved for, when the payment asked. */
  save_card_for: string | null;
}

/** The provider's payment id, or invalid_request. */
export function requireProviderReference(p: PaymentRef, driver: string): string {
  if (p.provider_reference === null) {
    throw errInvalidRequest(`\`${driver}\` needs the provider's payment id for \`${p.reference}\``);
  }
  return p.provider_reference;
}

/** The provider's transaction id, or invalid_request. */
export function requireTransactionId(p: PaymentRef, driver: string): string {
  if (p.transaction_id === null) {
    throw errInvalidRequest(
      `\`${driver}\` needs the provider's transaction id for \`${p.reference}\`; inquire the payment first`,
    );
  }
  return p.transaction_id;
}

/** A step the merchant takes before a payer-approved payment is paid. */
export type Completion = 'capture';

/** A card (or other instrument) a provider saved for later charges. */
export interface CardToken {
  /** The provider's token; a secret, stored encrypted. */
  token: string;
  last_four: string | null;
  brand: string | null;
  expiry_month: number | null;
  expiry_year: number | null;
  /** The provider customer the instrument belongs to. */
  provider_customer: string | null;
  /** card, or another instrument kind (paypal). */
  kind: string;
}

export function newCardToken(token: string, fields: Partial<CardToken> = {}): CardToken {
  return {
    token,
    last_four: null,
    brand: null,
    expiry_month: null,
    expiry_year: null,
    provider_customer: null,
    kind: 'card',
    ...fields,
  };
}

/** The provider's view of a payment. */
export interface Inquiry {
  status: Status;
  raw_status: string;
  reference: string | null;
  provider_reference: string | null;
  transaction_id: string | null;
  amount: Money | null;
  refunded: Money | null;
  method: Method | null;
  card: CardToken | null;
  completion: Completion | null;
  payer_country: string | null;
  /** What the merchant receives in the settlement currency, when reported. */
  settled: Money | null;
  /** What the customer paid in their own currency (informational). */
  customer_paid: Money | null;
  /** The provider's response, redacted. */
  raw: unknown;
}

export function newInquiry(status: Status, rawStatus: string, fields: Partial<Inquiry> = {}): Inquiry {
  return {
    status,
    raw_status: rawStatus,
    reference: null,
    provider_reference: null,
    transaction_id: null,
    amount: null,
    refunded: null,
    method: null,
    card: null,
    completion: null,
    payer_country: null,
    settled: null,
    customer_paid: null,
    raw: null,
    ...fields,
  };
}

/** A refund (or void, or capture) request. */
export interface RefundRequest {
  amount: Money;
  reason: string | null;
  /** The refund's idempotency key, unique per payment. */
  refund_reference: string;
}

export function newRefundRequest(amount: Money, fields: Partial<RefundRequest> = {}): RefundRequest {
  return { amount, reason: null, refund_reference: 'ref_' + randomToken(24), ...fields };
}

export type OperationStatus = 'succeeded' | 'pending' | 'failed';

/** What the provider said about a refund, void or capture. */
export interface OperationResult {
  status: OperationStatus;
  provider_id: string | null;
  amount: Money;
  raw: unknown;
}

/**
 * An HTTP request a provider sent: method, lower-cased headers, query pairs in order and the raw
 * body bytes (signatures are computed over those exact bytes).
 */
export class IncomingRequest {
  method: string;
  headers: Map<string, string>;
  query: QueryPair[];
  body: Buffer;

  constructor(method = 'POST', body: Buffer | Uint8Array | string = Buffer.alloc(0)) {
    this.method = method;
    this.headers = new Map();
    this.query = [];
    this.body = typeof body === 'string' ? Buffer.from(body, 'utf8') : Buffer.from(body);
  }

  /** A POST with a body. */
  static post(body: Buffer | Uint8Array | string): IncomingRequest {
    return new IncomingRequest('POST', body);
  }

  /** A GET with a query string (`a=1&b=2`). */
  static get(query: string): IncomingRequest {
    const r = new IncomingRequest('GET');
    r.query = parseForm(query.replace(/^\?/, ''));
    return r;
  }

  withHeader(name: string, value: string): this {
    this.headers.set(name.toLowerCase(), value);
    return this;
  }

  withQuery(name: string, value: string): this {
    this.query.push({ name, value });
    return this;
  }

  header(name: string): string | undefined {
    return this.headers.get(name.toLowerCase());
  }

  /** The first query parameter with this name. */
  queryValue(name: string): string | undefined {
    return this.query.find((p) => p.name === name)?.value;
  }

  /** The body as JSON (decode error when it isn't). */
  json(driver: string): Json {
    try {
      return decodeJson(this.body);
    } catch (error) {
      throw errDecode(driver, 'the callback body is not JSON: ' + (error as Error).message);
    }
  }

  /** The body as a URL-encoded form, in order. */
  form(): QueryPair[] {
    return parseForm(this.body.toString('utf8'));
  }

  /**
   * A callback's fields from a JSON object body (strings kept, other values as JSON text), else
   * the form body (POST), else the query.
   */
  fields(): Map<string, string> {
    try {
      const v = decodeJson(this.body);
      if (isObject(v)) {
        const out = new Map<string, string>();
        for (const [k, val] of Object.entries(v)) out.set(k, valueText(val));
        return out;
      }
    } catch {
      // not JSON
    }
    const out = new Map<string, string>();
    const form = this.form();
    if (form.length > 0 && this.method.toUpperCase() === 'POST') {
      for (const p of form) out.set(p.name, p.value);
      return out;
    }
    for (const p of this.query) out.set(p.name, p.value);
    return out;
  }
}

export type WebhookKind = 'payment' | 'refund' | 'void' | 'dispute';

/** A dispute, chargeback or reversal. */
export interface Dispute {
  id: string;
  state: string;
  reason: string | null;
}

/** A verified webhook, normalised. */
export interface WebhookEvent {
  provider: string;
  kind: WebhookKind;
  reference: string | null;
  provider_reference: string | null;
  transaction_id: string | null;
  status: Status;
  raw_status: string;
  /** Amount reported (for a refund: the refunded amount). */
  amount: Money | null;
  method: Method | null;
  /** Unique to this event at this provider; replays share it. */
  event_key: string;
  /** The signed timestamp (Unix seconds), when the provider signs one. */
  signed_at: bigint | null;
  card: CardToken | null;
  completion: Completion | null;
  payer_country: string | null;
  dispute: Dispute | null;
  raw: unknown;
}

export function newWebhookEvent(
  provider: string,
  status: Status,
  rawStatus: string,
  eventKey: string,
  fields: Partial<WebhookEvent> = {},
): WebhookEvent {
  return {
    provider,
    kind: 'payment',
    reference: null,
    provider_reference: null,
    transaction_id: null,
    status,
    raw_status: rawStatus,
    amount: null,
    method: null,
    event_key: eventKey,
    signed_at: null,
    card: null,
    completion: null,
    payer_country: null,
    dispute: null,
    raw: null,
    ...fields,
  };
}

/** A method the provider lists for an amount, with its customer charge. */
export interface ProviderMethod {
  method: Method;
  code: string;
  label: string;
  service_charge: Money;
  total: Money;
  image_url: string | null;
}

/** A browser return after verification where the provider signs it. */
export interface ReturnOutcome {
  reference: string | null;
  provider_reference: string | null;
  /** The provider signed the return and the signature was valid. */
  verified: boolean;
}

/** The HTTP response a provider expects after a webhook. */
export interface WebhookAck {
  status: number;
  contentType: string;
  body: string;
}

export function defaultWebhookAck(): WebhookAck {
  return { status: 200, contentType: 'application/json', body: '{"received":true}' };
}

/**
 * A payment provider. Every operation exists on every driver; one the provider has no API for
 * throws unsupported (extend {@link BaseGateway} for those defaults). Drivers are stateless: the
 * resolved config is passed to every call, so one driver serves every tenant.
 */
export interface Gateway {
  name(): string;
  configKeys(): ConfigKeys;
  capabilities(): Capabilities;
  checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout>;
  inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry>;
  refund(ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult>;
  void(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult>;
  capture(ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money): Promise<OperationResult>;
  cancel(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<OperationResult>;
  chargeSaved(ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken): Promise<Checkout>;
  /** Complete a payer-approved payment (PayPal: capture the approved order). */
  complete(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry>;
  providerMethods(ctx: Ctx, config: DriverConfig, amount: Money): Promise<ProviderMethod[]>;
  /** Verify a webhook over the raw request and normalise it; fails closed. */
  parseWebhook(ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent>;
  /** A cheap pre-filter for the single callback URL; never a reason to accept. */
  claimsWebhook(request: IncomingRequest): boolean;
  /** The default maximum age in seconds of a signed timestamp (0: not checked). */
  webhookTolerance(): bigint;
  verifyReturn(ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome>;
  webhookAck(): WebhookAck;
  /** Drivers that verify webhooks with I/O (PayPal fetches its certificate). */
  verifyWebhook?(ctx: Ctx, config: DriverConfig, request: IncomingRequest, keys: KeyStore): Promise<WebhookEvent>;
}

/** Verify a webhook with the driver's asynchronous verifier when it has one, else parse it. */
export function verifyWebhook(
  ctx: Ctx,
  g: Gateway,
  config: DriverConfig,
  request: IncomingRequest,
  keys: KeyStore,
): Promise<WebhookEvent> {
  if (g.verifyWebhook) return g.verifyWebhook(ctx, config, request, keys);
  return g.parseWebhook(ctx, config, request);
}

/** The defaults of the optional operations. */
export abstract class BaseGateway implements Gateway {
  constructor(readonly driverName: string) {}

  name(): string {
    return this.driverName;
  }

  abstract configKeys(): ConfigKeys;
  abstract capabilities(): Capabilities;
  abstract checkout(ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout>;
  abstract inquire(ctx: Ctx, config: DriverConfig, payment: PaymentRef): Promise<Inquiry>;
  abstract parseWebhook(ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent>;

  async refund(_ctx: Ctx, _config: DriverConfig, _payment: PaymentRef, _request: RefundRequest): Promise<OperationResult> {
    throw errUnsupported(this.driverName, Operation.Refund);
  }

  async void(_ctx: Ctx, _config: DriverConfig, _payment: PaymentRef): Promise<OperationResult> {
    throw errUnsupported(this.driverName, Operation.Void);
  }

  async capture(_ctx: Ctx, _config: DriverConfig, _payment: PaymentRef, _amount: Money): Promise<OperationResult> {
    throw errUnsupported(this.driverName, Operation.Capture);
  }

  async cancel(_ctx: Ctx, _config: DriverConfig, _payment: PaymentRef): Promise<OperationResult> {
    throw errUnsupported(this.driverName, Operation.Cancel);
  }

  async chargeSaved(_ctx: Ctx, _config: DriverConfig, _request: CheckoutRequest, _card: CardToken): Promise<Checkout> {
    throw errUnsupported(this.driverName, Operation.ChargeSavedCard);
  }

  async complete(_ctx: Ctx, _config: DriverConfig, _payment: PaymentRef): Promise<Inquiry> {
    throw errUnsupported(this.driverName, Operation.Complete);
  }

  async providerMethods(_ctx: Ctx, _config: DriverConfig, _amount: Money): Promise<ProviderMethod[]> {
    return [];
  }

  claimsWebhook(_request: IncomingRequest): boolean {
    return true;
  }

  webhookTolerance(): bigint {
    return 0n;
  }

  async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    return defaultReturn(request);
  }

  webhookAck(): WebhookAck {
    return defaultWebhookAck();
  }
}

/** Read reference, merchantOrderId, merchantRefNumber or merchant_order_id, unverified. */
export function defaultReturn(request: IncomingRequest): ReturnOutcome {
  const fields = request.fields();
  const out: ReturnOutcome = { reference: null, provider_reference: null, verified: false };
  for (const key of ['reference', 'merchantOrderId', 'merchantRefNumber', 'merchant_order_id']) {
    const v = fields.get(key);
    if (v !== undefined) {
      if (v !== '') out.reference = v;
      break;
    }
  }
  return out;
}

/** Sorted keys of a record. */
export function sortedKeys(m: Record<string, unknown> | Map<string, unknown>): string[] {
  const keys = m instanceof Map ? [...m.keys()] : Object.keys(m);
  return keys.sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
}

export type { Action };
