/**
 * An in-memory driver for tests: checkouts redirect to
 * https://fake.egypay.test/checkout/<reference>, webhooks are signed with HMAC-SHA256 of the
 * body in the x-egypay-fake-signature header, and every call is recorded so tests can assert on
 * it. Failures can be scripted with {@link FakeGateway.failNext} and
 * {@link FakeGateway.failCheckouts}.
 *
 * Every method reads and updates the state synchronously (no await in between), so concurrent
 * async callers see each change whole.
 */
import {
  BaseGateway,
  DriverConfig,
  IncomingRequest,
  JsonNumber,
  REDACTED,
  awaitApproval,
  checkoutRequestJson,
  currencyFacts,
  encodeJsonBytes,
  errDecode,
  errInvalidSignature,
  errMissingSignature,
  errProvider,
  isPaid,
  isReferenceCode,
  newCardToken,
  newInquiry,
  newWebhookEvent,
  parseCurrency,
  parseStatus,
  pointer,
  primaryMethod,
  redactedValue,
  redirect,
  referenceCode,
  toValue,
  validateCheckoutRequest,
  type Action,
  type Capabilities,
  type CardToken,
  type Checkout,
  type CheckoutRequest,
  type ConfigKeys,
  type Ctx,
  type Gateway,
  type Inquiry,
  type Money,
  type OperationResult,
  type PaymentRef,
  type RefundRequest,
  type ReturnOutcome,
  type Status,
  type WebhookEvent,
} from '../gateway/index.js';
import { hexEq, hmacSha256Hex, sha256Hex } from '../signature/index.js';

/** The header carrying a fake webhook's signature. */
export const signatureHeader = 'x-egypay-fake-signature';

/** The webhook secret of {@link fakeConfig}. */
export const testSecret = 'egypay-fake-webhook-secret';

/** A refund the fake made. */
export interface Refund {
  reference: string;
  amount: Money;
}

/** A charge of a saved card. */
export interface SavedCardCharge {
  reference: string;
  token: string;
}

interface State {
  statuses: Map<string, Status>;
  amounts: Map<string, Money>;
  checkouts: CheckoutRequest[];
  refunds: Refund[];
  voids: string[];
  inquiries: string[];
  failNext: unknown;
  failCheckouts: unknown;
  cards: Map<string, CardToken>;
  charges: SavedCardCharge[];
}

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);

/** The fake driver's configuration with the test secret. */
export function fakeConfig(): DriverConfig {
  return new DriverConfig('fake').credential('secret', testSecret);
}

/** The card token a saving checkout of reference stores. */
export function tokenFor(reference: string): string {
  return 'tok_' + reference;
}

/** A request carrying payload signed with secret. */
export function webhook(secret: string, payload: unknown): IncomingRequest {
  const body = encodeJsonBytes(payload);
  const sig = hmacSha256Hex(secret, body);
  return IncomingRequest.post(body).withHeader('content-type', 'application/json').withHeader(signatureHeader, sig);
}

/** A signed `paid` webhook for reference. */
export function paidWebhook(reference: string, amount: Money): IncomingRequest {
  return webhook(testSecret, {
    event_id: 'evt_' + reference + '_paid',
    reference,
    transaction_id: 'txn_' + reference,
    status: 'paid',
    amount_minor: amount.minor,
    currency: amount.currency,
  });
}

/** The fake driver. Its state lives in the instance; a fresh one is empty. */
export class FakeGateway extends BaseGateway {
  readonly #s: State = {
    statuses: new Map(),
    amounts: new Map(),
    checkouts: [],
    refunds: [],
    voids: [],
    inquiries: [],
    failNext: null,
    failCheckouts: null,
    cards: new Map(),
    charges: [],
  };

  constructor() {
    super('fake');
  }

  /** Set what inquire reports for reference. */
  setStatus(reference: string, status: Status): void {
    this.#s.statuses.set(reference, status);
  }

  /** Set the amount inquire reports for reference. */
  setAmount(reference: string, amount: Money): void {
    this.#s.amounts.set(reference, amount);
  }

  /** Make the next provider call fail with error. */
  failNext(error: unknown): void {
    this.#s.failNext = error ?? null;
  }

  /** Make every checkout fail with error until {@link clearCheckoutFailures}. */
  failCheckouts(error: unknown): void {
    this.#s.failCheckouts = error ?? null;
  }

  /** Stop {@link failCheckouts}. */
  clearCheckoutFailures(): void {
    this.#s.failCheckouts = null;
  }

  /** The saved-card charges made. */
  savedCardCharges(): SavedCardCharge[] {
    return this.#s.charges.map((c) => ({ ...c }));
  }

  /** Record a refund as if the fake had made it. */
  recordRefund(reference: string, amount: Money): void {
    this.#s.refunds.push({ reference, amount });
  }

  /** The checkout requests made. */
  checkouts(): CheckoutRequest[] {
    return [...this.#s.checkouts];
  }

  /** The refunds made. */
  refunds(): Refund[] {
    return this.#s.refunds.map((r) => ({ ...r }));
  }

  /** The references voided. */
  voids(): string[] {
    return [...this.#s.voids];
  }

  /** The references inquired. */
  inquiries(): string[] {
    return [...this.#s.inquiries];
  }

  #takeFailure(): void {
    const error = this.#s.failNext;
    this.#s.failNext = null;
    if (error !== null) throw error;
  }

  configKeys(): ConfigKeys {
    return { secrets: ['secret'], options: [], required: ['secret'] };
  }

  capabilities(): Capabilities {
    return {
      operations: ['checkout', 'inquire', 'refund', 'void', 'capture', 'cancel', 'webhook', 'return', 'charge_saved_card'],
      methods: ['card', 'wallet', 'fawry_reference', 'kiosk', 'bnpl', 'meeza'],
      signature_covers_outcome: true,
      signed_timestamp: false,
      partial_refunds: true,
      currencies: currencyFacts(),
    };
  }

  /**
   * Record the request and redirect to the fake checkout page (or a reference code for
   * reference-code methods).
   */
  async checkout(_ctx: Ctx, config: DriverConfig, request: CheckoutRequest): Promise<Checkout> {
    validateCheckoutRequest(request);
    if (this.#s.failCheckouts !== null) throw this.#s.failCheckouts;
    this.#takeFailure();
    this.#s.checkouts.push({ ...request });
    const v = request.options.save_card;
    if (v === true || v === 'true') {
      this.#s.cards.set(request.reference, newCardToken(tokenFor(request.reference), { last_four: '4242', brand: 'visa' }));
    }
    if (!this.#s.amounts.has(request.reference)) this.#s.amounts.set(request.reference, request.amount);
    let action: Action = redirect('https://fake.egypay.test/checkout/' + request.reference);
    const method = primaryMethod(request);
    if (method !== undefined && isReferenceCode(method)) {
      const network = method.type === 'kiosk' ? 'kiosk' : 'fawry';
      const n = Buffer.byteLength(request.reference, 'utf8') * 1000 + 7;
      action = referenceCode('9' + String(n).padStart(8, '0'), network, null, null);
    }
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: 'fake_' + request.reference,
      status: 'pending',
      action,
      amount: request.amount,
      raw_request: toValue(checkoutRequestJson(request)),
      raw_response: { id: 'fake_' + request.reference },
    };
  }

  /** Report the scripted status (pending by default), with the fake's refunds applied. */
  async inquire(_ctx: Ctx, _config: DriverConfig, payment: PaymentRef): Promise<Inquiry> {
    this.#takeFailure();
    this.#s.inquiries.push(payment.reference);
    let status = this.#s.statuses.get(payment.reference) ?? 'pending';
    const amount = this.#s.amounts.get(payment.reference) ?? payment.amount;
    let refunded = 0n;
    for (const r of this.#s.refunds) if (r.reference === payment.reference) refunded += r.amount.minor;
    const card = this.#s.cards.get(payment.reference);
    if (refunded > 0n && isPaid(status)) status = refunded >= amount.minor ? 'refunded' : 'partially_refunded';
    const inquiry = newInquiry(status, status);
    if (isPaid(status) && card !== undefined) inquiry.card = { ...card };
    if (refunded > 0n) inquiry.refunded = { minor: refunded, currency: amount.currency };
    inquiry.reference = payment.reference;
    inquiry.provider_reference = 'fake_' + payment.reference;
    inquiry.transaction_id = 'txn_' + payment.reference;
    inquiry.amount = amount;
    inquiry.raw = { status };
    return inquiry;
  }

  /** Charge a token made by a saving checkout (tok_...): the payment is paid at once. */
  override async chargeSaved(_ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken): Promise<Checkout> {
    this.#takeFailure();
    if (!card.token.startsWith('tok_')) throw errProvider(config.name, 422, 'invalid_token', 'unknown card token');
    this.#s.charges.push({ reference: request.reference, token: card.token });
    this.#s.checkouts.push({ ...request });
    this.#s.amounts.set(request.reference, request.amount);
    this.#s.statuses.set(request.reference, 'paid');
    return {
      provider: config.name,
      reference: request.reference,
      provider_reference: 'fake_' + request.reference,
      status: 'paid',
      action: awaitApproval('saved_card', null),
      amount: request.amount,
      raw_request: { reference: request.reference, token: REDACTED },
      raw_response: { status: 'paid' },
    };
  }

  /** Record the refund. */
  override async refund(_ctx: Ctx, _config: DriverConfig, payment: PaymentRef, request: RefundRequest): Promise<OperationResult> {
    this.#takeFailure();
    this.recordRefund(payment.reference, request.amount);
    return {
      status: 'succeeded',
      provider_id: 'fake_refund_' + request.refund_reference,
      amount: request.amount,
      raw: { refunded: request.amount.minor },
    };
  }

  /** Record the void. */
  override async void(_ctx: Ctx, _config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    this.#takeFailure();
    this.#s.voids.push(payment.reference);
    return { status: 'succeeded', provider_id: 'fake_void_' + payment.reference, amount: payment.amount, raw: { voided: true } };
  }

  /** Capture amount. */
  override async capture(_ctx: Ctx, _config: DriverConfig, payment: PaymentRef, amount: Money): Promise<OperationResult> {
    this.#takeFailure();
    return { status: 'succeeded', provider_id: 'fake_capture_' + payment.reference, amount, raw: { captured: amount.minor } };
  }

  /** Mark the payment cancelled at the fake. */
  override async cancel(_ctx: Ctx, _config: DriverConfig, payment: PaymentRef): Promise<OperationResult> {
    this.#takeFailure();
    this.setStatus(payment.reference, 'cancelled');
    return { status: 'succeeded', provider_id: null, amount: payment.amount, raw: { cancelled: true } };
  }

  /** Verify the HMAC-SHA256 signature and read the event. */
  async parseWebhook(_ctx: Ctx, config: DriverConfig, request: IncomingRequest): Promise<WebhookEvent> {
    const secret = config.secret('secret');
    const received = request.header(signatureHeader);
    if (received === undefined) throw errMissingSignature(config.name);
    if (!hexEq(hmacSha256Hex(secret, request.body), received)) throw errInvalidSignature(config.name);
    const payload = request.json(config.name);
    const field = (key: string): string | null => {
      const { found, value } = pointer(payload, '/' + key);
      return found && typeof value === 'string' ? value : null;
    };
    const raw = field('status');
    if (raw === null) throw errDecode(config.name, '`status` is missing');
    const status = parseStatus(raw);
    let currency = 'EGP';
    const code = field('currency');
    if (code !== null) currency = parseCurrency(code);
    const event = newWebhookEvent(config.name, status, status, field('event_id') ?? sha256Hex(request.body));
    const kind = field('kind');
    if (kind === 'refund') event.kind = 'refund';
    else if (kind === 'void') event.kind = 'void';
    event.reference = field('reference');
    event.transaction_id = field('transaction_id');
    if (event.reference !== null) event.provider_reference = 'fake_' + event.reference;
    const minor = pointer(payload, '/amount_minor').value;
    if (minor instanceof JsonNumber) {
      const n = minor.toBigInt();
      if (n !== undefined && n <= I64_MAX && n >= I64_MIN) event.amount = { minor: n, currency };
    }
    const token = field('card_token');
    if (token !== null) {
      event.card = newCardToken(token, { last_four: field('card_last_four'), brand: field('card_brand') });
    }
    event.raw = redactedValue(payload, config.secretValues());
    return event;
  }

  /** Read the reference; the fake doesn't sign returns. */
  override async verifyReturn(_ctx: Ctx, _config: DriverConfig, request: IncomingRequest): Promise<ReturnOutcome> {
    return { reference: request.fields().get('reference') ?? null, provider_reference: null, verified: false };
  }
}

/** A fake driver with empty state. */
export function newFake(): FakeGateway {
  return new FakeGateway();
}

export const constructors: Record<string, () => Gateway> = {
  fake: () => new FakeGateway(),
};
