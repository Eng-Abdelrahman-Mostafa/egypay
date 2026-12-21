/**
 * Routing with rules: the decision taken for an intent, the exchange rates locked for it, and the
 * attempts it starts.
 *
 * With no routing rules anywhere, nothing here runs: routing is exactly 0.2's. With rules, an
 * intent's plan (which rules matched, the route, the constraints, the resolved country) is taken
 * once, stored on the intent, and reused by every later call; the facts of the moment (circuits,
 * credentials, rates) are applied again each time. Rates are locked per intent and currency for
 * EGYPAY_FX_QUOTE_TTL seconds.
 */
import type { CheckoutRequest } from './gateway/checkout.js';
import { newReference } from './gateway/checkout.js';
import { missingKeys } from './gateway/config.js';
import { type Ctx, background, now as ctxNow } from './gateway/ctx.js';
import { errConfig, errNoGateway, errNotAllowed, errUnavailable } from './gateway/errors.js';
import { decodeJson, encodeJson, toValue } from './gateway/json.js';
import { type Money, parseCurrency } from './gateway/money.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import { type Rate, Rounding, newRate } from './fx/index.js';
import {
  type GatewayOption,
  allowsFailover,
  cloneRequest,
  intentOrFail,
  intentTemplate,
  requireOpen,
  reusableAttempt,
  saturatingAdd,
  skippedGateway,
  withIntent,
} from './intents.js';
import type { Payments, StartedPayment } from './payments.js';
import {
  type Candidate,
  type Decision,
  type GatewayFact,
  type GatewayFacts,
  type Limit,
  type MergedRules,
  type MoneySpec,
  type Plan,
  type RoutingContext,
  type RuleLayer,
  contextFromRequest,
  decisionCandidate,
  decisionRoute,
  gatewayFactsLocalCurrency,
  merge,
  mergedRulesIsLegacy,
  newLimit,
  limitStricter,
  planFixedCurrencies,
  planFor,
  planFromValue,
  planJson,
  refilter,
} from './routing/index.js';
import type { SkippedGateway } from './routing/routing.js';
import {
  type PaymentIntent,
  type Quote,
  findIntentId,
  insertQuote,
  latestQuote,
  storePlan as storeIntentPlan,
  updateIntent,
} from './store/intents.js';
import type { NewTransaction } from './store/store.js';

/** What a rules-routed attempt records besides a plain one. */
export interface RoutedColumns {
  baseAmount: Money | null;
  fxQuoteId: bigint | null;
  routingRule: string | null;
}

/** Copy the columns (and the intent) onto a new transaction; null columns add only the intent. */
export function fillRouted(c: RoutedColumns | null, n: NewTransaction, intent: PaymentIntent | null): void {
  if (intent !== null) n.intentId = intent.id;
  if (c === null) return;
  n.baseAmount = c.baseAmount;
  n.fxQuoteId = c.fxQuoteId;
  n.routingRule = c.routingRule;
}

interface LockedQuote {
  currency: string;
  id: bigint;
  reference: string;
}

/** The routing state of an intent, ready to use. */
interface IntentRouting {
  plan: Plan;
  decision: Decision;
  quotes: LockedQuote[];
}

function quoteFor(r: IntentRouting, currency: string): LockedQuote | null {
  return r.quotes.find((q) => q.currency === currency) ?? null;
}

function columns(r: IntentRouting, intent: PaymentIntent, candidate: Candidate): RoutedColumns {
  const out: RoutedColumns = { baseAmount: null, fxQuoteId: null, routingRule: r.decision.route_rule };
  if (candidate.currency !== intent.amount.currency) {
    out.baseAmount = intent.amount;
    const quote = quoteFor(r, candidate.currency);
    if (quote !== null) out.fxQuoteId = quote.id;
  }
  return out;
}

function quoteRate(q: Quote): Rate | null {
  let rate: Rate;
  try {
    rate = newRate(parseCurrency(q.baseCurrency), parseCurrency(q.presentmentCurrency), q.rate, q.per);
  } catch {
    return null;
  }
  if (q.rateDate !== null) rate.on = q.rateDate;
  rate.provider = q.rateProvider;
  return rate;
}

const equalFold = (a: string, b: string) => a.toLowerCase() === b.toLowerCase();

function specMinor(spec: MoneySpec | null, code: string): bigint | undefined {
  if (spec === null || !equalFold(spec.currency, code)) return undefined;
  return /^[+-]?\d+$/.test(spec.minor) ? clamp64(BigInt(spec.minor)) : undefined;
}

const I64_MAX = (1n << 63n) - 1n;
const clamp64 = (n: bigint): bigint | undefined => (n > I64_MAX || n < -(1n << 63n) ? undefined : n);
const maxBig = (a: bigint, b: bigint) => (a > b ? a : b);
const minBig = (a: bigint, b: bigint) => (a < b ? a : b);

/** A surcharge from the rules for gatewayName/method ('' = none) on amount (presentment currency). */
export function ruleSurcharge(plan: Plan, gatewayName: string, method: string, amount: Money): bigint {
  let total = 0n;
  const code = amount.currency;
  for (const spec of plan.surcharge ?? []) {
    if (
      (spec.gateway !== null && spec.gateway !== gatewayName) ||
      (spec.method !== null && (method === '' || spec.method !== method)) ||
      (spec.currency !== null && !equalFold(spec.currency, code))
    ) {
      continue;
    }
    let part = 0n;
    if (spec.bps !== null && /^[+-]?\d+$/.test(spec.bps)) {
      const bps = clamp64(BigInt(spec.bps));
      // Half-up on the basis points, like the fee schedule.
      if (bps !== undefined) part = saturatingAdd(part, wrapDiv(amount.minor * bps + 5_000n, 10_000n));
    }
    const fixed = specMinor(spec.fixed, code);
    if (fixed !== undefined) part = saturatingAdd(part, fixed);
    const minimum = specMinor(spec.min, code);
    if (minimum !== undefined) part = maxBig(part, minimum);
    const maximum = specMinor(spec.max, code);
    if (maximum !== undefined) part = minBig(part, maximum);
    total = saturatingAdd(total, maxBig(part, 0n));
  }
  return total;
}

/** Go's int64 (a*b+c)/d: the product wraps at 64 bits, the division truncates. */
function wrapDiv(n: bigint, d: bigint): bigint {
  return BigInt.asIntN(64, n) / d;
}

function requestKinds(request: CheckoutRequest): string[] {
  return request.methods.map((m) => m.type);
}

function scopeName(owner: Owner): string {
  return owner === CENTRAL_OWNER ? 'central' : 'tenant';
}

/** @internal The routing rule layers for owner from every source: the central ones, and for a tenant its own. */
export async function ruleLayers(p: Payments, ctx: Ctx, owner: Owner): Promise<RuleLayer[]> {
  const sources = p.e.rulesSources();
  const owners: Owner[] = [CENTRAL_OWNER];
  if (owner !== CENTRAL_OWNER) owners.push(owner);
  const layers: RuleLayer[] = [];
  for (const layerOwner of owners) {
    for (const source of sources) {
      const sctx = source.usesStorage() ? p.in(ctx, layerOwner) : ctx;
      layers.push(...(await source.rules(sctx, layerOwner)));
    }
  }
  return layers;
}

/**
 * The merged routing rules of p's scope (locked central rules, then the tenant's, then the rest of
 * the central ones). With none anywhere, the result is legacy and routing is exactly 0.2's. A
 * source's error (configured rules that don't parse) fails closed.
 */
export function routingRules(p: Payments, ctx: Ctx = background): Promise<MergedRules> {
  return mergedRules(p, ctx, p.owner(ctx));
}

async function mergedRules(p: Payments, ctx: Ctx, owner: Owner): Promise<MergedRules> {
  const layers = await ruleLayers(p, ctx, owner);
  const [merged, diagnostics] = merge(layers);
  for (const d of diagnostics) p.e.log().warn('egypay routing rules: ' + d.message, { code: d.code });
  return merged;
}

/** @internal What every gateway of owner can do now. */
export async function gatewayFacts(p: Payments, ctx: Ctx, owner: Owner): Promise<GatewayFacts> {
  const config = p.e.config();
  const facts: GatewayFacts = {
    gateways: {},
    rates: [],
    fx: { rounding: config.routing.fx.rounding, markup_bps: config.routing.fx.markup_bps },
    settings_route: [],
    country_currency: {},
  };
  const s = await p.e.ownerSettings(owner, ctx);
  if (s !== null) facts.settings_route = s.routeOrder().gateways();
  else if (config.routing.route.length === 0) facts.settings_route = [config.default];
  else facts.settings_route = [...config.routing.route];
  const names = [...facts.settings_route];
  for (const name of [...config.drivers.keys()].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))) {
    if (!names.includes(name)) names.push(name);
  }
  for (const name of names) {
    let driver;
    try {
      driver = await p.driverFor(owner, name, ctx);
    } catch {
      continue;
    }
    const dc = driver.config();
    const caps = driver.capabilities();
    const allowed = dc.methods() ?? [];
    const configured = dc.currencies() ?? [];
    let currencies: string[] | null;
    if (caps.currencies.currencies === null && configured.length === 0) {
      currencies = null;
    } else if (caps.currencies.currencies === null) {
      currencies = [...configured];
    } else if (configured.length === 0) {
      currencies = [...caps.currencies.currencies];
    } else {
      currencies = caps.currencies.currencies.filter((c) => configured.includes(c));
    }
    const limits: Record<string, Limit> = {};
    for (const [currency, minimum] of Object.entries(caps.currencies.minimums)) limits[currency] = newLimit(minimum, null);
    // min_minor/max_minor are in the gateway's own currency (limits_currency, else its single
    // configured currency, else EGP as in 0.2).
    const minMinor = dc.minMinor();
    const maxMinor = dc.maxMinor();
    if (minMinor !== undefined || maxMinor !== undefined) {
      let currency = 'EGP';
      const v = dc.get('limits_currency');
      if (v !== undefined && v !== '') currency = v.toUpperCase();
      else if (configured.length === 1) currency = configured[0];
      let limit = newLimit(minMinor ?? null, maxMinor ?? null);
      const existing = Object.hasOwn(limits, currency) ? limits[currency] : undefined;
      if (existing !== undefined) limit = limitStricter(existing, limit);
      limits[currency] = limit;
    }
    const methods = caps.methods.filter((m) => allowed.length === 0 || allowed.includes(m));
    const granularity: Record<string, string> = {};
    for (const [c, step] of Object.entries(caps.currencies.granularity)) granularity[c] = step.toString();
    const fact: GatewayFact = {
      driver: dc.driver,
      configured: missingKeys(driver.gateway().configKeys(), dc).length === 0,
      enabled: dc.isEnabled(),
      circuit_open: !(await driver.circuitClosed(ctx)),
      methods,
      currencies,
      method_currencies: caps.currencies.method_currencies,
      limits,
      granularity,
      default_currency: null,
      label: dc.label(),
    };
    const currency = dc.get('currency');
    if (currency !== undefined && currency !== '') fact.default_currency = currency.toUpperCase();
    facts.gateways[name] = fact;
  }
  return facts;
}

function parsePlan(text: string): Plan {
  return planFromValue(toValue(decodeJson(text)));
}

const dateOnly = (at: Date) => at.toISOString().slice(0, 10);

/**
 * The routing of an open intent: its stored plan (taken now when it has none and the scope has
 * rules), with today's facts and the rates locked for it. Null: no rules, 0.2 routing.
 */
async function routingFor(
  p: Payments,
  ctx: Ctx,
  owner: Owner,
  intent: PaymentIntent,
  routingContext: RoutingContext | null,
  methods: string[],
): Promise<IntentRouting | null> {
  const template = intentTemplate(intent);
  const contextFor = (): RoutingContext => {
    const c: RoutingContext = routingContext !== null ? { ...routingContext } : contextFromRequest(template);
    c.amount = intent.amount;
    return c;
  };
  let plan: Plan;
  let current: RoutingContext;
  if (intent.routingDecision !== null) {
    try {
      plan = parsePlan(intent.routingDecision);
    } catch (error) {
      throw errConfig(`intent ${intent.reference} routing: ${error instanceof Error ? error.message : String(error)}`);
    }
    current = contextFor();
  } else {
    const rules = await mergedRules(p, ctx, owner);
    if (mergedRulesIsLegacy(rules)) return null;
    current = contextFor();
    if (current.scope === null) current.scope = scopeName(owner);
    plan = planFor(rules, current, ctxNow(ctx), {});
    plan = await storePlan(p, ctx, owner, intent, plan);
  }
  if (plan.legacy) return null;
  if (methods.length > 0) current.methods = [...methods];
  const facts = await gatewayFacts(p, ctx, owner);
  const quotes = await lockRates(p, ctx, owner, intent, plan, facts);
  const decision = refilter(plan, current, facts);
  const setQuote = (candidates: Candidate[]) => {
    for (const candidate of candidates) {
      if (candidate.rate === null) continue;
      const q = quotes.find((x) => x.currency === candidate.currency);
      if (q !== undefined) candidate.quote = q.reference;
    }
  };
  setQuote(decision.candidates);
  setQuote(decision.dropped);
  return { plan, decision, quotes };
}

/** Store plan on the intent unless another request stored one first (that one wins). */
async function storePlan(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent, plan: Plan): Promise<Plan> {
  const text = encodeJson(planJson(plan), { sortKeys: false });
  const contextText = encodeJson(plan.context);
  const stored = await storeIntentPlan(p.in(ctx, owner), intent.id, text, plan.rules_hash, plan.country.value, contextText);
  if (stored === null || stored.routingDecision === null) return plan;
  try {
    return parsePlan(stored.routingDecision);
  } catch (error) {
    throw errConfig(`intent routing: ${error instanceof Error ? error.message : String(error)}`);
  }
}

/** Lock (or reuse) a rate from the intent's currency to every currency the plan may present in, and put them in facts. */
async function lockRates(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent, plan: Plan, facts: GatewayFacts): Promise<LockedQuote[]> {
  const base = intent.amount.currency;
  let wanted = planFixedCurrencies(plan);
  if (plan.country.value !== null) {
    const local = gatewayFactsLocalCurrency(facts, plan.country.value);
    if (local !== undefined && !wanted.includes(local)) {
      wanted.push(local);
      wanted.sort();
    }
  }
  wanted = wanted.filter((c) => c !== base);
  const out: LockedQuote[] = [];
  if (wanted.length === 0) return out;
  const rates = p.e.rates();
  const settings = p.e.config().routing.fx;
  const sctx = p.in(ctx, owner);
  const at = ctxNow(ctx);
  const today = dateOnly(at);
  for (const currency of wanted) {
    let to: string;
    try {
      to = parseCurrency(currency);
    } catch {
      continue;
    }
    const latest = await latestQuote(sctx, owner, intent.id, currency);
    if (latest !== null && latest.expiresAt.getTime() > at.getTime()) {
      const rate = quoteRate(latest);
      if (rate !== null) {
        facts.rates.push(rate);
        out.push({ currency, id: latest.id, reference: latest.reference });
        continue;
      }
    }
    const rate = await rates.rate(ctx, base, to, today);
    if (rate === null) continue;
    const generation = latest !== null ? latest.generation + 1n : 1n;
    const markup = plan.markup_bps ?? settings.markup_bps;
    const rounding = settings.rounding || Rounding.HalfUp;
    // A concurrent request may insert the same generation first: its quote wins.
    const quote = await insertQuote(sctx, {
      tenantId: owner,
      reference: 'fxq_' + newReference().slice(4),
      intentId: intent.id,
      generation,
      baseMinor: intent.amount.minor,
      baseCurrency: base,
      presentmentCurrency: currency,
      rate: rate.rate,
      per: rate.per,
      rateDate: rate.on ?? null,
      rateProvider: rate.provider,
      rounding,
      markupBps: BigInt(markup),
      expiresAt: new Date(at.getTime() + Math.max(settings.quote_ttl_seconds, 60) * 1000),
    });
    if (quote !== null) {
      const stored = quoteRate(quote);
      if (stored !== null) {
        facts.rates.push(stored);
        out.push({ currency, id: quote.id, reference: quote.reference });
      }
    }
  }
  return out;
}

/** The routing decision of an intent with today's facts (with its trace); null when the scope has no rules. */
export async function decision(p: Payments, intentReference: string, ctx: Ctx = background): Promise<Decision | null> {
  const intent = await intentOrFail(p, ctx, intentReference);
  const r = await routingFor(p, ctx, p.owner(ctx), intent, null, []);
  return r === null ? null : r.decision;
}

/**
 * Take the intent's routing decision again with the current rules (after a rules change, or a new
 * country signal). Refused while an attempt is in doubt.
 */
export async function refreshDecision(
  p: Payments,
  intentReference: string,
  routingContext: RoutingContext | null = null,
  ctx: Ctx = background,
): Promise<Decision | null> {
  let intent = await intentOrFail(p, ctx, intentReference);
  requireOpen(intent);
  const owner = p.owner(ctx);
  // An attempt without a page (being created, or timed out) blocks any change.
  await reusableAttempt(p, ctx, owner, intent, '', null);
  await updateIntent(p.in(ctx, owner), intent.id, { routing_decision: null, rules_hash: null });
  intent = await intentOrFail(p, ctx, intentReference);
  const r = await routingFor(p, ctx, owner, intent, routingContext, []);
  return r === null ? null : r.decision;
}

/** Evaluate the scope's rules for routingContext without storing anything (a dry run; rates come from the rate source, unlocked). */
export async function simulate(p: Payments, routingContext: RoutingContext, ctx: Ctx = background): Promise<Decision> {
  const owner = p.owner(ctx);
  const rules = await mergedRules(p, ctx, owner);
  const c: RoutingContext = { ...routingContext };
  if (c.scope === null) c.scope = scopeName(owner);
  const plan = planFor(rules, c, ctxNow(ctx), { verbose: true });
  const facts = await gatewayFacts(p, ctx, owner);
  const wanted = planFixedCurrencies(plan);
  if (plan.country.value !== null) {
    const local = gatewayFactsLocalCurrency(facts, plan.country.value);
    if (local !== undefined && !wanted.includes(local)) {
      wanted.push(local);
      wanted.sort();
    }
  }
  const rates = p.e.rates();
  const today = dateOnly(ctxNow(ctx));
  for (const currency of wanted) {
    let to: string;
    try {
      to = parseCurrency(currency);
    } catch {
      continue;
    }
    if (to === c.amount.currency) continue;
    const rate = await rates.rate(ctx, c.amount.currency, to, today);
    if (rate !== null) facts.rates.push(rate);
  }
  return refilter(plan, c, facts);
}

/** The intent with intent's id, falling back to intent. */
async function reloadIntent(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent): Promise<PaymentIntent> {
  return (await findIntentId(p.in(ctx, owner), intent.id)) ?? intent;
}

/** @internal The rules path of a routed checkout; null when the scope has no rules. */
export async function checkoutByRules(
  p: Payments,
  ctx: Ctx,
  owner: Owner,
  intent: PaymentIntent,
  request: CheckoutRequest,
  routingContext: RoutingContext | null,
): Promise<StartedPayment | null> {
  const r = await routingFor(p, ctx, owner, intent, routingContext, requestKinds(request));
  if (r === null) return null;
  const template = intentTemplate(intent);
  template.methods = [...request.methods];
  const skipped: SkippedGateway[] = [];
  let lastError: unknown = null;
  for (const candidate of decisionRoute(r.decision)) {
    const attempt = cloneRequest(template);
    attempt.reference = newReference();
    const amount = candidate.amount ?? intent.amount;
    const extra = ruleSurcharge(r.plan, candidate.gateway, '', amount);
    attempt.amount = { minor: saturatingAdd(amount.minor, extra), currency: amount.currency };
    if (extra > 0n) attempt.metadata.egypay_surcharge_minor = extra as never;
    if (r.decision.route_rule !== null) attempt.metadata.egypay_routing_rule = r.decision.route_rule;
    const reference = attempt.reference;
    let started: StartedPayment;
    try {
      started = await p.startAttempt(ctx, owner, candidate.gateway, attempt, intent, null, columns(r, intent, candidate));
    } catch (error) {
      if (!allowsFailover(error)) throw error;
      p.e.log().warn('egypay routed past a gateway', { gateway: candidate.gateway, error: error instanceof Error ? error.message : String(error) });
      skipped.push(await skippedGateway(p, ctx, owner, candidate.gateway, reference, error));
      lastError = error;
      continue;
    }
    return withIntent(started, await reloadIntent(p, ctx, owner, intent), skipped);
  }
  throw lastError ?? errNoGateway();
}

/** @internal The rules path of execute: the chosen gateway must be in the decision. */
export async function executeByRules(
  p: Payments,
  ctx: Ctx,
  owner: Owner,
  intent: PaymentIntent,
  request: CheckoutRequest,
  gatewayName: string,
  method: string,
): Promise<StartedPayment | null> {
  const r = await routingFor(p, ctx, owner, intent, null, method !== '' ? [method] : []);
  if (r === null) return null;
  if (Object.hasOwn(r.plan.deny, gatewayName)) throw errNotAllowed(gatewayName, 'denied by rule ' + r.plan.deny[gatewayName]);
  if (r.plan.allow_only !== null && !r.plan.allow_only.includes(gatewayName)) {
    throw errNotAllowed(gatewayName, "not in the rules' allow-list");
  }
  const candidate = decisionCandidate(r.decision, gatewayName);
  if (candidate === null) {
    for (const dropped of r.decision.dropped) {
      if (dropped.gateway === gatewayName) throw errUnavailable(gatewayName, dropped.reason ?? '');
    }
    throw errNotAllowed(gatewayName, 'not offered for this intent');
  }
  const amount = candidate.amount ?? intent.amount;
  const extra = saturatingAdd(p.e.fees().surchargeFor(gatewayName, amount, method).minor, ruleSurcharge(r.plan, gatewayName, method, amount));
  request.amount = { minor: saturatingAdd(amount.minor, extra), currency: amount.currency };
  if (extra > 0n) request.metadata.egypay_surcharge_minor = extra as never;
  if (r.decision.route_rule !== null) request.metadata.egypay_routing_rule = r.decision.route_rule;
  const started = await p.startAttempt(ctx, owner, gatewayName, request, intent, null, columns(r, intent, candidate));
  return withIntent(started, await reloadIntent(p, ctx, owner, intent));
}

/** @internal The picker rows of the rules path; null when the scope has no rules. */
export async function optionsByRules(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent): Promise<GatewayOption[] | null> {
  const r = await routingFor(p, ctx, owner, intent, null, []);
  if (r === null) return null;
  const schedule = p.e.fees();
  const out: GatewayOption[] = [];
  const open = intent.status === 'open';
  for (const candidate of [...r.decision.candidates, ...r.decision.dropped]) {
    if (candidate.reason === 'not_configured') continue;
    let driver;
    try {
      driver = await p.driverFor(owner, candidate.gateway, ctx);
    } catch {
      continue;
    }
    const config = driver.config();
    const amount = candidate.amount ?? intent.amount;
    const methods = candidate.methods.length > 0 ? candidate.methods : [...driver.capabilities().methods];
    for (const method of methods) {
      const extra = saturatingAdd(schedule.surchargeFor(candidate.gateway, amount, method).minor, ruleSurcharge(r.plan, candidate.gateway, method, amount));
      const total: Money = { minor: saturatingAdd(amount.minor, extra), currency: amount.currency };
      let reason = candidate.reason;
      if (reason === null && !open) reason = 'the intent is ' + intent.status;
      const option: GatewayOption = {
        gateway: candidate.gateway,
        driver: config.driver,
        label: candidate.label ?? config.label(),
        logo: config.logo(),
        method,
        total,
        surcharge: { minor: extra, currency: amount.currency },
        fees: schedule.quote(candidate.gateway, total, method, false),
        min: null,
        max: null,
        available: candidate.available && open,
        reason,
        provider_method: null,
        provider_charge: null,
        provider_label: null,
        role: candidate.role,
      };
      if (candidate.rate !== null) option.rate = candidate.rate;
      if (amount.currency !== intent.amount.currency) option.base_amount = intent.amount;
      out.push(option);
    }
  }
  return out;
}
