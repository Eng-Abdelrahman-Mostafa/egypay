/**
 * Payment intents: what is to be paid, before (and across) gateways.
 *
 * Three ways to collect one intent:
 *
 *   - Routed: checkoutRouted tries the route's gateways in order, failing over only when the
 *     provider certainly holds nothing (see the routing module).
 *   - Picker: createIntent, then options lists every gateway × method that can take it (label,
 *     logo, surcharge, fees, limits) for the customer to choose, then execute runs the choice.
 *   - Two-step: the same calls, from a payment page that offers wallets, reference codes, cards
 *     and the rest after the order exists.
 *
 * Every attempt is a payment of its own (its own reference, pinned to its gateway, settled only by
 * that gateway's verified callbacks or inquiries). The first paid attempt pays the intent; a later
 * paid attempt is flagged needs_review (the customer paid twice).
 */
import { createHash } from 'node:crypto';
import {
  type CheckoutRequest,
  checkoutRequestJson,
  newReference,
  parseCheckoutRequest,
  validateCheckoutRequest,
} from './gateway/checkout.js';
import { missingKeys } from './gateway/config.js';
import { type Ctx, background } from './gateway/ctx.js';
import {
  EgypayError,
  errCircuitOpen,
  errConfig,
  errFramework,
  errIdempotencyConflict,
  errInvalidRequest,
  errInvalidState,
  errNotFound,
  errUnavailable,
} from './gateway/errors.js';
import type { ProviderMethod, RefundRequest } from './gateway/gateway.js';
import { decodeJson, isObject, toValue } from './gateway/json.js';
import type { Method } from './gateway/method.js';
import type { Money } from './gateway/money.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { Status } from './gateway/status.js';
import { isPaid } from './gateway/status.js';
import type { Breakdown } from './fees/index.js';
import { FxError, type Rate, refundShare } from './fx/index.js';
import { availability } from './manager.js';
import { type Payments, StartedPayment, type Update, normalizeCountry, startedFrom } from './payments.js';
import { checkoutByRules, executeByRules, optionsByRules } from './routed.js';
import { type Route, type SkippedGateway, newRoute } from './routing/routing.js';
import type { Role, RoutingContext } from './routing/index.js';
import {
  type PaymentIntent,
  claimIntentPaid,
  findIntent,
  findIntentByKey,
  findIntentId,
  insertIntent,
  intentAttempts,
  intentIsOpen,
  lockIntent,
  setRefundBase,
  updateIntent,
} from './store/intents.js';
import * as store from './store/store.js';
import type { PaymentRefund, PaymentTransaction } from './store/store.js';

/** The customer's choice in the picker: a gateway, optionally a method, and options for the attempt. */
export class Selection {
  constructor(
    readonly gateway: string,
    readonly method: Method | null = null,
    readonly options: Record<string, unknown> = {},
  ) {}

  /** Choose a method. */
  withMethod(method: Method): Selection {
    return new Selection(this.gateway, method, this.options);
  }

  /** Add an option for the attempt. */
  withOption(key: string, value: unknown): Selection {
    return new Selection(this.gateway, this.method, { ...this.options, [key]: value });
  }
}

/** Choose gateway. */
export function newSelection(gatewayName: string): Selection {
  return new Selection(gatewayName);
}

/** One gateway × method the picker offers for an intent. */
export interface GatewayOption {
  gateway: string;
  driver: string;
  label: string;
  logo: string;
  /** The method kind. */
  method: string;
  /** What the customer pays (the amount plus the surcharge). */
  total: Money;
  /** What is added for this gateway and method. */
  surcharge: Money;
  /** The fees on the total. */
  fees: Breakdown;
  /** The gateway's configured limits. */
  min: Money | null;
  max: Money | null;
  /** Whether it can be chosen now; reason says why not. */
  available: boolean;
  reason: string | null;
  /** The provider's own method, when it lists them. */
  provider_method: Method | null;
  /** What the provider collects on top of the amount. */
  provider_charge: Money | null;
  /** The provider's label for the method. */
  provider_label: string | null;
  /** The intent's amount when the total is in another currency. */
  base_amount?: Money;
  /** The exchange rate used. */
  rate?: Rate;
  /** route or picker_only (rules routing only). */
  role?: Role;
}

function intentFingerprint(request: CheckoutRequest): string {
  return createHash('sha256').update(`intent|${request.amount.minor}|${request.amount.currency}`).digest('hex');
}

/** @internal Whether a failure proves the provider holds nothing (routing may move on). */
export function allowsFailover(error: unknown): boolean {
  return error instanceof EgypayError && error.allowsFailover();
}

function methodKind(method: Method | null): string {
  return method === null ? 'default' : method.type;
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/** @internal The started payment with its intent (and the gateways passed over). */
export function withIntent(s: StartedPayment, intent: PaymentIntent | null, skipped: SkippedGateway[] = s.skipped): StartedPayment {
  return new StartedPayment(s.payment, s.checkout, s.replayed, intent, skipped);
}

/**
 * Create an intent for request (its amount, currency, customer, items, description, metadata
 * and options become every attempt's). With an idempotency key, the same key returns the same
 * intent (a different amount or currency is idempotency_conflict).
 */
export function createIntent(p: Payments, request: CheckoutRequest, ctx: Ctx = background): Promise<PaymentIntent> {
  return openIntent(p, ctx, p.owner(ctx), request);
}

async function openIntent(p: Payments, ctx: Ctx, owner: Owner, request: CheckoutRequest): Promise<PaymentIntent> {
  validateCheckoutRequest(request);
  const tenant = owner;
  const sctx = p.in(ctx, owner);
  const fingerprint = intentFingerprint(request);
  if (request.idempotency_key !== null && request.idempotency_key !== undefined) {
    const existing = await findIntentByKey(sctx, tenant, request.idempotency_key);
    if (existing !== null) {
      if (existing.fingerprint === null || existing.fingerprint !== fingerprint) throw errIdempotencyConflict(request.idempotency_key);
      return existing;
    }
  }
  let beneficiary = '';
  if (request.on_behalf_of !== null && request.on_behalf_of !== undefined) {
    if (owner !== CENTRAL_OWNER || request.on_behalf_of === '') {
      throw errInvalidRequest('only the central application collects on behalf of a tenant');
    }
    const tenants = p.e.tenancy();
    if (tenants !== null) {
      let found;
      try {
        found = await tenants.tenant(ctx, request.on_behalf_of);
      } catch (error) {
        throw errFramework(messageOf(error), error);
      }
      if (found === undefined) throw errNotFound(`tenant \`${request.on_behalf_of}\``);
    }
    beneficiary = request.on_behalf_of;
  }
  const reference = 'pi_' + newReference().slice(4);
  const template: CheckoutRequest = { ...request, reference: '', idempotency_key: null };
  const intent = await insertIntent(sctx, {
    tenantId: tenant,
    reference,
    idempotencyKey: request.idempotency_key,
    fingerprint,
    amount: request.amount,
    description: request.description,
    customer: toValue(request.customer),
    items: toValue(request.items),
    metadata: request.metadata,
    template: toValue(checkoutRequestJson(template)),
    beneficiaryId: beneficiary,
  });
  if (intent !== null) return intent;
  // Lost a race on the idempotency key.
  const key = request.idempotency_key ?? '';
  const existing = await findIntentByKey(sctx, tenant, key);
  if (existing === null) throw errIdempotencyConflict(key);
  return existing;
}

/** An intent of p's scope by reference (null when there is none). */
export function findScopeIntent(p: Payments, reference: string, ctx: Ctx = background): Promise<PaymentIntent | null> {
  const owner = p.owner(ctx);
  return findIntent(p.in(ctx, owner), owner, reference);
}

/** @internal The intent with reference (`not_found` when there is none). */
export async function intentOrFail(p: Payments, ctx: Ctx, reference: string): Promise<PaymentIntent> {
  const intent = await findScopeIntent(p, reference, ctx);
  if (intent === null) throw errNotFound(`payment intent \`${reference}\``);
  return intent;
}

/** The attempts of an intent, oldest first. */
export async function attempts(p: Payments, intentReference: string, ctx: Ctx = background): Promise<PaymentTransaction[]> {
  const intent = await intentOrFail(p, ctx, intentReference);
  return intentAttempts(p.in(ctx, p.owner(ctx)), intent.id);
}

/**
 * Cancel an open intent (no new attempts start; attempts already started still settle, and a
 * late payment is flagged for review).
 */
export async function cancelIntent(p: Payments, intentReference: string, ctx: Ctx = background): Promise<PaymentIntent> {
  const intent = await intentOrFail(p, ctx, intentReference);
  const sctx = p.in(ctx, p.owner(ctx));
  await store.transaction(sctx, async () => {
    const current = await lockIntent(sctx, intent.id);
    if (current.status === 'paid') throw errInvalidState(current.reference, 'paid', 'cancelled');
    await updateIntent(sctx, intent.id, { status: 'cancelled' });
  });
  return intentOrFail(p, ctx, intentReference);
}

/**
 * @internal The checkout request every attempt of intent starts from: a new reference, no
 * idempotency key, the intent's amount.
 */
export function intentTemplate(intent: PaymentIntent): CheckoutRequest {
  let request: CheckoutRequest;
  try {
    request = parseCheckoutRequest(decodeJson(intent.template));
  } catch (error) {
    throw errConfig(`intent ${intent.reference}: ${messageOf(error)}`);
  }
  request.reference = newReference();
  request.idempotency_key = null;
  request.amount = intent.amount;
  if (!isObject(request.metadata)) request.metadata = {};
  if (!isObject(request.options)) request.options = {};
  return request;
}

/** @internal A copy of request deep enough to change its reference, amount, methods, metadata and options. */
export function cloneRequest(request: CheckoutRequest): CheckoutRequest {
  return {
    ...request,
    methods: [...request.methods],
    items: [...request.items],
    metadata: { ...request.metadata },
    options: { ...request.options },
  };
}

/** @internal Refuse an intent that is not open. */
export function requireOpen(intent: PaymentIntent): void {
  if (!intentIsOpen(intent)) throw errInvalidState(intent.reference, intent.status, 'paid again');
}

/**
 * @internal An attempt of intent that is still open and can be shown again (same gateway and
 * method, a page or code the customer can still use). gatewayName null and method null match any.
 */
export async function reusableAttempt(
  p: Payments,
  ctx: Ctx,
  owner: Owner,
  intent: PaymentIntent,
  gatewayName: string | null,
  method: string | null,
): Promise<StartedPayment | null> {
  const list = await intentAttempts(p.in(ctx, owner), intent.id);
  const open = (a: PaymentTransaction) => a.status === 'pending' || a.status === 'requires_action';
  // An attempt still open without a page or code is being created, or its outcome is unknown (a
  // timeout): the provider may hold a payment, so no other attempt starts until reconciliation
  // settles it.
  for (const a of list) {
    if (open(a) && a.action === null) {
      const status = a.lastError !== null ? "awaiting the provider's confirmation" : 'being created';
      throw errInvalidState(a.reference, status, 'followed by another attempt of ' + intent.reference);
    }
  }
  for (let i = list.length - 1; i >= 0; i--) {
    const a = list[i];
    if (!open(a) || a.action === null) continue;
    if (gatewayName !== null && a.provider !== gatewayName) continue;
    if (method !== null && methodKind(a.method) !== method) continue;
    return withIntent(startedFrom(a, a.action, true), intent);
  }
  return null;
}

/**
 * Collect request through the gateways of route (null: the owner's route setting, else
 * EGYPAY_ROUTE, else the default gateway), primary first; with routing rules and no explicit
 * route, the rules decide.
 *
 * A gateway is skipped when it is unavailable, and routing moves on after a failure only when the
 * provider certainly holds nothing (EgypayError.allowsFailover). Any other failure (a timeout, a
 * server error) stops routing and is thrown: the attempt stays pending for reconciliation, and no
 * second gateway is charged. With an idempotency key, a repeat returns the open attempt instead
 * of starting another.
 */
export function checkoutRouted(p: Payments, request: CheckoutRequest, route: Route | null = null, ctx: Ctx = background): Promise<StartedPayment> {
  return routedCheckout(p, ctx, request, route, null);
}

/**
 * Collect request with the scope's routing rules and an explicit routing context (country
 * signals, customer groups, channel…). With no rules, this is checkoutRouted.
 */
export function checkoutRoutedWith(p: Payments, request: CheckoutRequest, context: RoutingContext | null, ctx: Ctx = background): Promise<StartedPayment> {
  return routedCheckout(p, ctx, request, null, context);
}

async function routedCheckout(
  p: Payments,
  ctx: Ctx,
  request: CheckoutRequest,
  route: Route | null,
  routingContext: RoutingContext | null,
): Promise<StartedPayment> {
  const owner = p.owner(ctx);
  const intent = await openIntent(p, ctx, owner, request);
  requireOpen(intent);
  const reused = await reusableAttempt(p, ctx, owner, intent, null, null);
  if (reused !== null) return reused;
  // An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
  if (route === null || route.isEmpty()) {
    const started = await checkoutByRules(p, ctx, owner, intent, request, routingContext);
    if (started !== null) return started;
  }
  const chosen = route !== null && !route.isEmpty() ? route.gateways() : await settingsRoute(p, ctx, owner);
  const template = intentTemplate(intent);
  template.methods = [...request.methods];
  const skipped: SkippedGateway[] = [];
  let lastError: unknown = null;
  for (const name of chosen) {
    const attempt = cloneRequest(template);
    attempt.reference = newReference();
    const reference = attempt.reference;
    let started: StartedPayment;
    try {
      started = await p.startAttempt(ctx, owner, name, attempt, intent, null, null);
    } catch (error) {
      if (!allowsFailover(error)) throw error;
      p.e.log().warn('egypay routed past a gateway', { gateway: name, error: messageOf(error) });
      skipped.push(await skippedGateway(p, ctx, owner, name, reference, error));
      lastError = error;
      continue;
    }
    return withIntent(started, intent, skipped);
  }
  throw lastError ?? errUnavailable('route', 'the route names no gateway');
}

/** @internal The gateway a routed checkout passed over (with its attempt's reference when one was stored). */
export async function skippedGateway(p: Payments, ctx: Ctx, owner: Owner, name: string, reference: string, cause: unknown): Promise<SkippedGateway> {
  const stored = await store.find(p.in(ctx, owner), owner, reference);
  return { gateway: name, reason: messageOf(cause), reference: stored !== null ? reference : null };
}

/**
 * @internal The gateways of the owner's route setting, else EGYPAY_ROUTE, else the default gateway
 * (names, not a Route: a Route has a then method, so a promise of one never settles).
 */
export async function settingsRoute(p: Payments, ctx: Ctx, owner: Owner): Promise<string[]> {
  const s = await p.e.ownerSettings(owner, ctx);
  if (s !== null) return s.routeOrder().gateways();
  const config = p.e.config();
  if (config.routing.route.length === 0) return newRoute(config.default).gateways();
  return newRoute(...config.routing.route).gateways();
}

function check(fn: () => void): EgypayError | null {
  try {
    fn();
    return null;
  } catch (error) {
    if (error instanceof EgypayError) return error;
    throw error;
  }
}

/**
 * Every gateway × method that could take intentReference now, for a picker: from the owner's
 * route plus every gateway with credentials for the owner, each method the gateway offers (and is
 * enabled for), with its label, logo, surcharge, fees and limits. Options that are disabled, out
 * of range or behind an open circuit are included with available false and the reason; gateways
 * without credentials are left out.
 */
export async function options(p: Payments, intentReference: string, ctx: Ctx = background): Promise<GatewayOption[]> {
  const intent = await intentOrFail(p, ctx, intentReference);
  const owner = p.owner(ctx);
  const byRules = await optionsByRules(p, ctx, owner, intent);
  if (byRules !== null) return byRules;
  const s = await p.e.ownerSettings(owner, ctx);
  const config = p.e.config();
  const names = s !== null ? s.routeOrder().gateways() : [...config.routing.route];
  for (const name of [...config.drivers.keys()].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))) {
    if (!names.includes(name)) names.push(name);
  }
  const schedule = p.e.fees();
  const out: GatewayOption[] = [];
  for (const name of names) {
    let driver;
    try {
      driver = await p.driverFor(owner, name, ctx);
    } catch {
      continue;
    }
    const dc = driver.config();
    // A gateway without this owner's credentials isn't an option at all.
    if (missingKeys(driver.gateway().configKeys(), dc).length > 0) continue;
    const allowed = dc.methods() ?? [];
    const isAllowed = (kind: string) => allowed.length === 0 || allowed.includes(kind);
    // A provider that lists its own methods (with its own customer charges) for this amount is
    // asked; when it can't answer, the static method list stands.
    const closed = await driver.circuitClosed(ctx);
    let listed: ProviderMethod[] = [];
    if (closed) {
      try {
        listed = await driver.gateway().providerMethods(ctx, dc, intent.amount);
      } catch (error) {
        p.e.log().warn('egypay provider method list failed', { gateway: name, error: messageOf(error) });
        listed = [];
      }
    }
    const rows: Array<{ method: string; listed: ProviderMethod | null }> = [];
    if (listed.length === 0) {
      for (const method of driver.capabilities().methods) if (isAllowed(method)) rows.push({ method, listed: null });
    } else {
      for (const l of listed) if (isAllowed(l.method.type)) rows.push({ method: l.method.type, listed: l });
    }
    const currency = intent.amount.currency;
    for (const r of rows) {
      const surcharge = schedule.surchargeFor(name, intent.amount, r.method);
      const total: Money = { minor: saturatingAdd(intent.amount.minor, surcharge.minor), currency };
      let problem = check(() => availability(driver, total, [r.method], true));
      if (problem === null && !closed) problem = errCircuitOpen(name);
      const open = intentIsOpen(intent);
      const minMinor = dc.minMinor();
      const maxMinor = dc.maxMinor();
      const option: GatewayOption = {
        gateway: name,
        driver: dc.driver,
        label: dc.label(),
        logo: dc.logo(),
        method: r.method,
        total,
        surcharge,
        fees: schedule.quote(name, total, r.method, false),
        min: minMinor === undefined ? null : { minor: minMinor, currency },
        max: maxMinor === undefined ? null : { minor: maxMinor, currency },
        available: problem === null && open,
        reason: problem !== null ? problem.message : !open ? 'the intent is ' + intent.status : null,
        provider_method: null,
        provider_charge: null,
        provider_label: null,
      };
      if (r.listed !== null) {
        option.provider_method = r.listed.method;
        option.provider_label = r.listed.label;
        if (r.listed.total.currency === currency) {
          const charge = r.listed.total.minor - intent.amount.minor;
          option.provider_charge = { minor: charge > 0n ? charge : 0n, currency };
        }
      }
      out.push(option);
    }
  }
  return out;
}

const I64_MAX = (1n << 63n) - 1n;
const I64_MIN = -(1n << 63n);

/** @internal a + b, saturating at the int64 bounds. */
export function saturatingAdd(a: bigint, b: bigint): bigint {
  const sum = a + b;
  if (sum > I64_MAX) return I64_MAX;
  if (sum < I64_MIN) return I64_MIN;
  return sum;
}

/**
 * Run the customer's choice for intentReference: an attempt on the chosen gateway with the chosen
 * method (and the gateway's surcharge added). Choosing the same gateway and method again returns
 * the open attempt instead of starting another. No failover: the customer chose this gateway.
 */
export async function execute(p: Payments, intentReference: string, selection: Selection, ctx: Ctx = background): Promise<StartedPayment> {
  const intent = await intentOrFail(p, ctx, intentReference);
  requireOpen(intent);
  const owner = p.owner(ctx);
  const kind = methodKind(selection.method);
  const reused = await reusableAttempt(p, ctx, owner, intent, selection.gateway, kind);
  if (reused !== null) return reused;
  const request = intentTemplate(intent);
  if (selection.method !== null) request.methods = [selection.method];
  for (const [k, v] of Object.entries(selection.options)) request.options[k] = v as never;
  const chosen = selection.method !== null ? selection.method.type : '';
  const byRules = await executeByRules(p, ctx, owner, intent, cloneRequest(request), selection.gateway, chosen);
  if (byRules !== null) return byRules;
  const extra = p.e.fees().surchargeFor(selection.gateway, intent.amount, chosen);
  if (extra.minor > 0n) {
    request.amount = { minor: saturatingAdd(intent.amount.minor, extra.minor), currency: intent.amount.currency };
    request.metadata.egypay_surcharge_minor = extra.minor as never;
  }
  const started = await p.startAttempt(ctx, owner, selection.gateway, request, intent, null, null);
  return withIntent(started, intent);
}

/**
 * Whether an attempt may ask its provider to complete: not when another attempt of its intent
 * already won, or another live attempt claimed a completion. Call it inside the transaction that
 * claims.
 */
export async function intentAllowsCompletion(ctx: Ctx, payment: PaymentTransaction): Promise<boolean> {
  if (payment.intentId === null) return true;
  // The payment's row first, then the intent's: the order a status report takes them in, so a
  // completion claim and a settlement of the same attempt never wait on each other.
  await store.lock(ctx, payment.id);
  const intent = await lockIntent(ctx, payment.intentId);
  if (intent.paidTransactionId !== null && intent.paidTransactionId !== payment.id) return false;
  for (const other of await intentAttempts(ctx, payment.intentId)) {
    if (
      other.id !== payment.id &&
      other.completionRequestedAt !== null &&
      other.status !== 'failed' &&
      other.status !== 'expired' &&
      other.status !== 'cancelled'
    ) {
      return false;
    }
  }
  return true;
}

function plannedCountry(decision: string): string | null {
  let plan: unknown;
  try {
    plan = toValue(decodeJson(decision));
  } catch {
    return null;
  }
  if (!isObject(plan) || plan.country_sensitive !== true) return null;
  const country = plan.country;
  if (!isObject(country)) return null;
  return typeof country.value === 'string' ? country.value : null;
}

/**
 * The review reason of a status report for an attempt of an intent: a payer from another country
 * than the one the route was chosen for, and a second paid attempt (the first paid attempt pays
 * the intent). Runs under the payment's row lock.
 */
export async function intentReview(ctx: Ctx, current: PaymentTransaction, u: Update, transition: boolean, target: Status, review: string): Promise<string> {
  if (current.intentId === null) return review;
  const join = (reason: string) => {
    review = review === '' ? reason : review + '; ' + reason;
  };
  const reported = u.payerCountry === null ? '' : normalizeCountry(u.payerCountry);
  let paidFrom = '';
  if (transition && target === 'paid') {
    paidFrom = reported;
    if (paidFrom === '' && current.payerCountry !== null) paidFrom = current.payerCountry;
  } else if (!transition && isPaid(current.status) && current.payerCountry === null) {
    paidFrom = reported;
  }
  if (paidFrom !== '') {
    const intent = await findIntentId(ctx, current.intentId);
    if (intent !== null && intent.routingDecision !== null) {
      const routed = plannedCountry(intent.routingDecision);
      if (routed !== null && routed !== paidFrom) join(`country_mismatch: routed ${routed}, card ${paidFrom}`);
    }
  }
  if (transition && target === 'paid') {
    const intent = await lockIntent(ctx, current.intentId);
    const won = intent.paidTransactionId !== null ? intent.paidTransactionId === current.id : await claimIntentPaid(ctx, intent.id, current.id);
    if (!won) join(`intent ${intent.reference} was already paid by another attempt: the customer paid twice`);
  }
  return review;
}

/**
 * Refund an amount in the intent's (base) currency from a payment collected in another one: the
 * presentment amount is the proportional share (exact, half-up), and the last refund takes
 * exactly what is left so the totals match. A payment in its intent's currency is refunded as is.
 */
export async function refundInBase(
  p: Payments,
  reference: string,
  baseAmount: Money,
  request: RefundRequest,
  ctx: Ctx = background,
): Promise<PaymentRefund> {
  const payment = await p.findOrFail(reference, ctx);
  const out: RefundRequest = { ...request };
  if (payment.baseAmount === null) {
    out.amount = baseAmount;
    return p.refund(reference, out, ctx);
  }
  const sctx = p.in(ctx, payment.tenantId);
  const refunds = await store.refundsOf(sctx, payment.id);
  let baseBefore = 0n;
  let presentmentBefore = 0n;
  for (const refund of refunds) {
    if (refund.status === 'failed' || refund.refundReference === request.refund_reference) continue;
    if (refund.baseAmountMinor !== null) baseBefore += refund.baseAmountMinor;
    presentmentBefore += refund.amountMinor;
  }
  try {
    out.amount = refundShare(
      payment.baseAmount,
      payment.amount,
      baseAmount,
      { minor: baseBefore, currency: payment.baseAmount.currency },
      { minor: presentmentBefore, currency: payment.amount.currency },
    );
  } catch (error) {
    if (error instanceof FxError) throw error.gateway();
    throw error;
  }
  const refund = await p.refund(reference, out, ctx);
  await setRefundBase(sctx, refund.id, baseAmount.minor);
  refund.baseAmountMinor = baseAmount.minor;
  return refund;
}
