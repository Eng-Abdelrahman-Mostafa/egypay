/**
 * The pure evaluation: rules + context + clock → a Plan (what is snapshotted on an intent), and
 * plan + gateway facts → a Decision (re-run whenever the snapshot is used).
 *
 * Nothing here does I/O (beyond loading the built-in country table once) or reads a clock or a
 * global: the same inputs give the same decision in every language port (the conformance vectors
 * under spec/vectors/egypay/routing pin it).
 */
import { readFileSync } from 'node:fs';
import { JsonNumber, isObject, type Json } from '../gateway/json.js';
import { parseCurrency, type Money } from '../gateway/money.js';
import {
  asciiEqualFold,
  asciiLower,
  asciiUpper,
  contains,
  dict,
  hasKey,
  parseInt64,
  parseUint,
  sortStrings,
  sortedSet,
} from './ascii.js';
import {
  contextRedacted,
  contextResolveCountry,
  contextValue,
  isCountryAttribute,
  isLowercaseAttribute,
  isRedactedAttribute,
  parseCountrySource,
  type AttrValue,
  type CountryResolution,
  type RoutingContext,
} from './context.js';
import { FxError, RateTable, Rounding, convert, isRounding, type Rate } from '../fx/index.js';
import { mergedRulesHash, mergedRulesIsLegacy, type MergedRules } from './merge.js';
import {
  CondAll,
  CondAny,
  CondNot,
  CurrencyBase,
  CurrencyLocal,
  FallbackDefault,
  FallbackNone,
  KindConstrain,
  KindRoute,
  OpAny,
  OpBetween,
  OpContainsAll,
  OpDisjoint,
  OpEq,
  OpExists,
  OpIn,
  OpIntersects,
  OpMissing,
  OpNe,
  OpNotIn,
  OpTime,
  PickerListed,
  PickerListedThenConfigured,
  UseGateways,
  UseSettingsRoute,
  actionMarkup,
  currencyChoiceCode,
  moneySpecMinorUnits,
  newRouteEntry,
  parseCurrencyChoice,
  parseU32,
  type Condition,
  type CurrencyChoice,
  type DefaultRoute,
  type Fallback,
  type Leaf,
  type Picker,
  type RouteEntry,
  type Rule,
  type SurchargeSpec,
} from './rules.js';
import {
  asObject,
  decodeAction,
  decodeCurrencyChoice,
  decodeDefaultRoute,
  decodeRouteEntries,
  defaultRouteJsonValue,
  entriesJsonValue,
  enumOf,
  surchargeJsonValue,
} from './rules_json.js';

const HalfUp = Rounding.HalfUp;

/** What evaluation knows about one gateway of the owner. */
export interface GatewayFact {
  /** The driver behind the config name. */
  driver: string;
  /** The owner has every required credential. */
  configured: boolean;
  /** Option enabled (default true). */
  enabled: boolean;
  /** The circuit breaker is open. */
  circuit_open: boolean;
  /** The method kinds it offers (the driver's, narrowed by option methods); empty = unknown. */
  methods: string[];
  /** The presentment currencies it takes (the fact sheet narrowed by option currencies); null = any. */
  currencies: string[] | null;
  /** Methods available only in some currencies. */
  method_currencies: Record<string, string[]>;
  /** Per-currency limits ({"USD": {"min_minor": "50"}}). */
  limits: Record<string, Limit>;
  /** The per-currency step ({"KWD": "10"}). */
  granularity: Record<string, string>;
  /** The currency it settles in by default, when it has one. */
  default_currency: string | null;
  /** The display name. */
  label: string | null;
}

/** A fact with its defaults (enabled, the rest empty). */
export function newGatewayFact(driver = ''): GatewayFact {
  return {
    driver,
    configured: false,
    enabled: true,
    circuit_open: false,
    methods: [],
    currencies: null,
    method_currencies: dict(),
    limits: dict(),
    granularity: dict(),
    default_currency: null,
    label: null,
  };
}

/** Whether the gateway takes currency. */
export function gatewayFactTakes(f: GatewayFact, currency: string): boolean {
  if (f.currencies === null) return true;
  return f.currencies.some((c) => asciiEqualFold(c, currency));
}

/** The step amounts in currency must be a multiple of. */
export function gatewayFactStep(f: GatewayFact, currency: string): bigint {
  if (hasKey(f.granularity, currency)) {
    const step = parseInt64(f.granularity[currency]);
    if (step !== undefined && step > 0n) return step;
  }
  return 1n;
}

/** A minimum and/or maximum in one currency (minor units as decimal strings). */
export interface Limit {
  min_minor: string | null;
  max_minor: string | null;
}

/** A limit (null: no bound). */
export function newLimit(min: bigint | null, max: bigint | null): Limit {
  return { min_minor: min === null ? null : min.toString(), max_minor: max === null ? null : max.toString() };
}

const parseOptInt = (text: string | null): bigint | null => (text === null ? null : (parseInt64(text) ?? null));

/** The minimum, when set and well-formed. */
export function limitMin(l: Limit): bigint | null {
  return parseOptInt(l.min_minor);
}

/** The maximum, when set and well-formed. */
export function limitMax(l: Limit): bigint | null {
  return parseOptInt(l.max_minor);
}

/** The stricter of two limits. */
export function limitStricter(l: Limit, other: Limit): Limit {
  const pick = (a: bigint | null, b: bigint | null, larger: boolean): bigint | null => {
    if (a !== null && b !== null) return a > b === larger ? a : b;
    return a ?? b;
  };
  return newLimit(pick(limitMin(l), limitMin(other), true), pick(limitMax(l), limitMax(other), false));
}

/**
 * Everything evaluation needs to know at the moment it runs: the owner's gateways, the rates (for
 * a stored intent: its locked quotes), FX settings, the settings route and the country → currency
 * table.
 */
export interface GatewayFacts {
  /** By config name. */
  gateways: Record<string, GatewayFact>;
  rates: Rate[];
  fx: FxFacts;
  /** The 0.2 route (egypay.route setting, EGYPAY_ROUTE, else the default gateway). */
  settings_route: string[];
  /** Country → currency (empty: the built-in table). */
  country_currency: Record<string, string>;
}

/** No gateways, no rates. */
export function newGatewayFacts(): GatewayFacts {
  return { gateways: dict(), rates: [], fx: { rounding: HalfUp, markup_bps: 0 }, settings_route: [], country_currency: dict() };
}

/** The FX inputs of an evaluation. */
export interface FxFacts {
  rounding: Rounding;
  /** The configured markup in basis points (a rule's wins). */
  markup_bps: number;
}

/** The JSON form of FX facts (markup_bps as a string). */
export function fxFactsJson(f: FxFacts): Record<string, string> {
  return { rounding: f.rounding || HalfUp, markup_bps: String(f.markup_bps) };
}

let builtin: Map<string, string> | undefined;

function builtinCountryCurrency(): Map<string, string> {
  if (!builtin) {
    const table = JSON.parse(readFileSync(new URL('../../data/country-currency.json', import.meta.url), 'utf8')) as Record<
      string,
      string
    >;
    builtin = new Map(Object.entries(table));
  }
  return builtin;
}

/** The currency of country. */
export function gatewayFactsLocalCurrency(f: GatewayFacts, country: string): string | undefined {
  if (hasKey(f.country_currency, country)) return f.country_currency[country];
  return builtinCountryCurrency().get(country);
}

// ---- reading facts ----------------------------------------------------------------------------

type Obj = Record<string, unknown>;

function field(o: Obj, key: string): unknown {
  return hasKey(o, key) ? o[key] : undefined;
}

function decodeStrings(v: unknown, what: string): string[] | null {
  if (v === undefined || v === null) return null;
  if (!Array.isArray(v) || v.some((s) => typeof s !== 'string')) throw new Error(`${what} must be an array of strings`);
  return [...(v as string[])];
}

function decodeString(v: unknown, what: string): string | null {
  if (v === undefined || v === null) return null;
  if (typeof v !== 'string') throw new Error(`${what} must be a string`);
  return v;
}

function decodeBool(v: unknown, what: string, def: boolean): boolean {
  if (v === undefined || v === null) return def;
  if (typeof v !== 'boolean') throw new Error(`${what} must be a boolean`);
  return v;
}

function decodeMap<T>(v: unknown, what: string, item: (x: unknown, what: string) => T): Record<string, T> {
  const out = dict<T>();
  if (v === undefined || v === null) return out;
  if (!isObject(v)) throw new Error(`${what} must be an object`);
  for (const [k, x] of Object.entries(v)) out[k] = item(x, `${what}.${k}`);
  return out;
}

/** Reads a gateway fact (enabled defaults to true, the rest to empty). */
export function gatewayFactFromValue(value: unknown): GatewayFact {
  const f = newGatewayFact();
  if (value === null || value === undefined) return f;
  if (!isObject(value)) throw new Error('a gateway fact must be an object');
  const o = value as Obj;
  f.driver = decodeString(field(o, 'driver'), 'driver') ?? '';
  f.configured = decodeBool(field(o, 'configured'), 'configured', false);
  f.enabled = decodeBool(field(o, 'enabled'), 'enabled', true);
  f.circuit_open = decodeBool(field(o, 'circuit_open'), 'circuit_open', false);
  f.methods = decodeStrings(field(o, 'methods'), 'methods') ?? [];
  f.currencies = decodeStrings(field(o, 'currencies'), 'currencies');
  f.method_currencies = decodeMap(field(o, 'method_currencies'), 'method_currencies', (x, w) => decodeStrings(x, w) ?? []);
  f.limits = decodeMap(field(o, 'limits'), 'limits', (x, w) => {
    if (x === null) return newLimit(null, null);
    if (!isObject(x)) throw new Error(`${w} must be an object`);
    return {
      min_minor: decodeString(field(x, 'min_minor'), `${w}.min_minor`),
      max_minor: decodeString(field(x, 'max_minor'), `${w}.max_minor`),
    };
  });
  f.granularity = decodeMap(field(o, 'granularity'), 'granularity', (x, w) => decodeString(x, w) ?? '');
  f.default_currency = decodeString(field(o, 'default_currency'), 'default_currency');
  f.label = decodeString(field(o, 'label'), 'label');
  return f;
}

/** Reads a rate ({"from", "to", "rate", "per", "on", "provider"}). */
export function rateFromValue(value: unknown): Rate {
  if (!isObject(value)) throw new Error('a rate must be an object');
  const o = value as Obj;
  const currency = (key: string) => parseCurrency(decodeString(field(o, key), key) ?? '');
  return {
    from: currency('from'),
    to: currency('to'),
    rate: decodeString(field(o, 'rate'), 'rate') ?? '',
    per: decodeString(field(o, 'per'), 'per') ?? '',
    on: decodeString(field(o, 'on'), 'on'),
    provider: decodeString(field(o, 'provider'), 'provider') ?? '',
  };
}

/** Reads FX facts: rounding (default half_up) and markup_bps (a string or a number). */
export function fxFactsFromValue(value: unknown): FxFacts {
  const out: FxFacts = { rounding: HalfUp, markup_bps: 0 };
  if (value === null || value === undefined) return out;
  if (!isObject(value)) throw new Error('fx must be an object');
  const o = value as Obj;
  const rounding = field(o, 'rounding');
  if (rounding !== undefined && rounding !== null) {
    if (typeof rounding !== 'string' || !isRounding(rounding)) throw new Error(`unknown rounding mode \`${String(rounding)}\``);
    out.rounding = rounding;
  }
  const markup = field(o, 'markup_bps');
  if (typeof markup === 'string') {
    const n = parseU32(markup);
    if (n === undefined) throw new Error(`markup_bps: \`${markup}\` is not a u32`);
    out.markup_bps = n;
  } else if (markup instanceof JsonNumber || typeof markup === 'number') {
    const n = parseUint(markup instanceof JsonNumber ? markup.text : String(markup), 32);
    if (n === undefined) throw new Error('markup_bps: not a u32');
    out.markup_bps = Number(n);
  } else if (markup !== undefined && markup !== null) {
    throw new Error('markup_bps: expected an integer string');
  }
  return out;
}

/** Reads gateway facts (absent fields are empty). */
export function gatewayFactsFromValue(value: unknown): GatewayFacts {
  const f = newGatewayFacts();
  if (value === null || value === undefined) return f;
  if (!isObject(value)) throw new Error('facts must be an object');
  const o = value as Obj;
  f.gateways = decodeMap(field(o, 'gateways'), 'gateways', (x) => gatewayFactFromValue(x));
  const rates = field(o, 'rates');
  if (rates !== undefined && rates !== null) {
    if (!Array.isArray(rates)) throw new Error('rates must be an array');
    f.rates = rates.map(rateFromValue);
  }
  if (hasKey(o, 'fx')) f.fx = fxFactsFromValue(o.fx);
  f.settings_route = decodeStrings(field(o, 'settings_route'), 'settings_route') ?? [];
  f.country_currency = decodeMap(field(o, 'country_currency'), 'country_currency', (x, w) => decodeString(x, w) ?? '');
  return f;
}

// ---- plans and decisions ----------------------------------------------------------------------

/** Route or picker_only. */
export type Role = 'route' | 'picker_only';

/** Tried by a routed checkout, in order. */
export const RoleRoute: Role = 'route';
/** Offered by the picker only (picker listed_then_configured). */
export const RolePickerOnly: Role = 'picker_only';

/** Where the route of a plan comes from: a matched route rule (rule set) or the rule set's default. */
export interface RouteSource {
  /** The matched route rule; null: no route rule matched. */
  rule: RouteRule | null;
}

/** The route of a matched route rule. */
export interface RouteRule {
  id: string;
  gateways: RouteEntry[];
  /** Its default currency. */
  currency: CurrencyChoice | null;
  /** What happens when every entry is unavailable. */
  fallback: Fallback;
  picker: Picker;
}

/** The tagged JSON form: {"type": "rule", …} or {"type": "default"}. */
export function routeSourceJson(s: RouteSource): Record<string, unknown> {
  if (!s.rule) return { type: 'default' };
  const out: Record<string, unknown> = {
    type: 'rule',
    id: s.rule.id,
    gateways: entriesJsonValue(s.rule.gateways),
    fallback: s.rule.fallback,
    picker: s.rule.picker,
  };
  if (s.rule.currency !== null) out.currency = s.rule.currency;
  return out;
}

/** Reads the tagged form. */
export function routeSourceFromValue(value: unknown): RouteSource {
  const o = asObject(value, 'route');
  const kind = o.str('type');
  if (kind === 'default') return { rule: null };
  if (kind !== 'rule') throw new Error(`route: unknown variant \`${kind}\``);
  const id = o.str('id');
  const gateways = decodeRouteEntries(field(o.m, 'gateways'));
  const currency = decodeCurrencyChoice(o, 'currency');
  const fallback = enumOf(o, 'fallback', [FallbackNone, FallbackDefault]);
  const picker = enumOf(o, 'picker', [PickerListed, PickerListedThenConfigured]);
  return { rule: { id, gateways, currency, fallback, picker } };
}

/** One condition's outcome, for the trace (the actual value is omitted for customer.id and metadata.*). */
export interface TraceCondition {
  attr: string;
  op: string;
  /** The value it had (normalised), when not redacted (null: none). */
  actual: Json | null;
  result: boolean;
}

/** One rule's outcome, for the trace. */
export interface TraceStep {
  /** The rule id. */
  rule: string;
  /** route / constrain. */
  kind: string;
  matched: boolean;
  /** Why it wasn't evaluated (disabled, earlier_route_matched), in verbose traces. */
  skipped: string | null;
  /** The leaf conditions. */
  conditions: TraceCondition[];
}

/** A currency forced by a constraint, with its id (JSON: [choice, rule]). */
export interface ForcedCurrency {
  choice: CurrencyChoice;
  rule: string;
}

/**
 * Steps 1–3 of the evaluation: what is stored on an intent. Optional sets are null when absent
 * (an empty set is present and empty).
 */
export interface Plan {
  /** The SHA-256 of the canonical merged rule set. */
  rules_hash: string;
  /** No rules and the settings route; routing behaves exactly as in 0.2. */
  legacy: boolean;
  /** The matched route rule, or the default. */
  route: RouteSource;
  /** The default route (for fallback default and when no rule matched). */
  default: DefaultRoute;
  /** The matched constraint ids, in evaluation order. */
  constraints: string[];
  /** The gateways denied, with the first constraint that denied them. */
  deny: Record<string, string>;
  /** The intersection of allow_only lists (null: no constraint has one). */
  allow_only: string[] | null;
  /** The intersection of method allow-lists (null: none). */
  allow_methods: string[] | null;
  /** The union of deny_methods. */
  deny_methods: string[];
  forced_currency: ForcedCurrency | null;
  /** A surcharge override from the first matching constraint that has one. */
  surcharge: SurchargeSpec[] | null;
  /** An FX markup from the matching rules (constraint first, then the route rule). */
  markup_bps: number | null;
  /** The route rule says the country decides the price. */
  country_sensitive: boolean;
  /** The tags of every matched rule. */
  tags: string[];
  /** The resolved country. */
  country: CountryResolution;
  /** The redacted context. */
  context: Record<string, Json>;
  /** The rules' outcomes. */
  steps: TraceStep[];
}

/** The plan as stored (JSON value). */
export function planJson(p: Plan): Record<string, unknown> {
  return {
    rules_hash: p.rules_hash,
    legacy: p.legacy,
    route: routeSourceJson(p.route),
    default: defaultRouteJsonValue(p.default),
    constraints: p.constraints,
    deny: p.deny,
    allow_only: p.allow_only,
    allow_methods: p.allow_methods,
    deny_methods: p.deny_methods,
    forced_currency: p.forced_currency ? [p.forced_currency.choice, p.forced_currency.rule] : null,
    surcharge: p.surcharge ? p.surcharge.map(surchargeJsonValue) : null,
    markup_bps: p.markup_bps,
    country_sensitive: p.country_sensitive,
    tags: p.tags,
    country: p.country,
    context: p.context,
    steps: p.steps.map(traceStepJson),
  };
}

/** A trace step's JSON (skipped and conditions omitted when empty). */
export function traceStepJson(s: TraceStep): Record<string, unknown> {
  const out: Record<string, unknown> = { rule: s.rule, kind: s.kind, matched: s.matched };
  if (s.skipped !== null) out.skipped = s.skipped;
  if (s.conditions.length > 0) {
    out.conditions = s.conditions.map((c) => {
      const tc: Record<string, unknown> = { attr: c.attr, op: c.op, result: c.result };
      if (c.actual !== null) tc.actual = c.actual;
      return tc;
    });
  }
  return out;
}

/** Reads a stored plan (surcharge specs are read leniently, as stored). */
export function planFromValue(value: unknown): Plan {
  if (!isObject(value)) throw new Error('a plan must be an object');
  const o = value as Obj;
  const strings = (key: string) => decodeStrings(field(o, key), key);
  const forced = field(o, 'forced_currency');
  let forcedCurrency: ForcedCurrency | null = null;
  if (forced !== undefined && forced !== null) {
    const pair = decodeStrings(forced, 'forced_currency') ?? [];
    if (pair.length !== 2) throw new Error('forced_currency must be [currency, rule]');
    forcedCurrency = { choice: parseCurrencyChoice(pair[0]), rule: pair[1] };
  }
  const surcharge = field(o, 'surcharge');
  const markup = field(o, 'markup_bps');
  let markupBps: number | null = null;
  if (markup !== undefined && markup !== null) {
    const n = parseUint(markup instanceof JsonNumber ? markup.text : String(markup), 32);
    if (n === undefined) throw new Error('markup_bps must be a u32');
    markupBps = Number(n);
  }
  const route = field(o, 'route');
  const def = field(o, 'default');
  const country = field(o, 'country');
  const context = field(o, 'context');
  const steps = field(o, 'steps');
  return {
    rules_hash: decodeString(field(o, 'rules_hash'), 'rules_hash') ?? '',
    legacy: decodeBool(field(o, 'legacy'), 'legacy', false),
    route: route === undefined || route === null ? { rule: null } : routeSourceFromValue(route),
    default: def === undefined || def === null ? { use: '' as DefaultRoute['use'], gateways: [], picker: null } : decodeDefaultRoute(def),
    constraints: strings('constraints') ?? [],
    deny: decodeMap(field(o, 'deny'), 'deny', (x, w) => decodeString(x, w) ?? ''),
    allow_only: strings('allow_only'),
    allow_methods: strings('allow_methods'),
    deny_methods: strings('deny_methods') ?? [],
    forced_currency: forcedCurrency,
    surcharge: surcharge === undefined || surcharge === null ? null : decodeAction({ surcharge }).surcharge,
    markup_bps: markupBps,
    country_sensitive: decodeBool(field(o, 'country_sensitive'), 'country_sensitive', false),
    tags: strings('tags') ?? [],
    country: countryResolutionFromValue(country),
    context: isObject(context) ? (context as Record<string, Json>) : dict(),
    steps: Array.isArray(steps) ? steps.map(traceStepFromValue) : [],
  };
}

function countryResolutionFromValue(value: unknown): CountryResolution {
  const out: CountryResolution = { value: null, source: null, signals: dict(), ip_anonymous: false };
  if (!isObject(value)) return out;
  const o = value as Obj;
  out.value = decodeString(field(o, 'value'), 'country.value');
  const source = decodeString(field(o, 'source'), 'country.source');
  out.source = source === null ? null : (parseCountrySource(source) ?? null);
  out.signals = decodeMap(field(o, 'signals'), 'country.signals', (x, w) => decodeString(x, w));
  out.ip_anonymous = decodeBool(field(o, 'ip_anonymous'), 'country.ip_anonymous', false);
  return out;
}

function traceStepFromValue(value: unknown): TraceStep {
  if (!isObject(value)) throw new Error('a trace step must be an object');
  const o = value as Obj;
  const conditions = field(o, 'conditions');
  return {
    rule: decodeString(field(o, 'rule'), 'rule') ?? '',
    kind: decodeString(field(o, 'kind'), 'kind') ?? '',
    matched: decodeBool(field(o, 'matched'), 'matched', false),
    skipped: decodeString(field(o, 'skipped'), 'skipped'),
    conditions: Array.isArray(conditions)
      ? conditions.map((c) => {
          const m = (isObject(c) ? c : {}) as Obj;
          const actual = field(m, 'actual');
          return {
            attr: decodeString(field(m, 'attr'), 'attr') ?? '',
            op: decodeString(field(m, 'op'), 'op') ?? '',
            actual: actual === undefined ? null : (actual as Json),
            result: decodeBool(field(m, 'result'), 'result', false),
          };
        })
      : [],
  };
}

/** Every presentment currency the plan names explicitly (not base, not local), sorted. */
export function planFixedCurrencies(p: Plan): string[] {
  const out: string[] = [];
  const add = (c: CurrencyChoice | null) => {
    if (c === null) return;
    const code = currencyChoiceCode(c);
    if (code !== undefined) out.push(code);
  };
  if (p.forced_currency) add(p.forced_currency.choice);
  if (p.route.rule) {
    add(p.route.rule.currency);
    for (const entry of p.route.rule.gateways) {
      add(entry.currency);
      if (entry.currency_fallback !== null) out.push(asciiUpper(entry.currency_fallback));
    }
  }
  for (const entry of p.default.gateways) add(entry.currency);
  return sortedSet(out);
}

/** A gateway of a decision. */
export interface Candidate {
  gateway: string;
  /** route or picker_only. */
  role: Role;
  /** The method kinds offered through it (empty: the gateway's own, unknown here). */
  methods: string[];
  /** The presentment currency. */
  currency: string;
  /** The presentment amount (before any surcharge), when computed. */
  amount: Money | null;
  /** The rate used, when converted. */
  rate: Rate | null;
  /** The locked quote's reference, for a stored intent. */
  quote: string | null;
  /** The route entry's label. */
  label: string | null;
  /** Whether it can be used. */
  available: boolean;
  /**
   * Why not (closed vocabulary: denied_by:<rule>, not_in_allow_only, not_configured, disabled,
   * circuit_open, currency_unsupported:<CUR>, method_unavailable, below_minimum, above_maximum,
   * rate_not_found, amount_too_small).
   */
  reason: string | null;
}

/** The routing decision: candidates in order, what was dropped and why, and the trace. */
export interface Decision {
  rules_hash: string;
  /** The matched route rule (null: the default route). */
  route_rule: string | null;
  /** The matched constraints. */
  constraints: string[];
  /** The usable gateways, route role first. */
  candidates: Candidate[];
  /** The gateways that were considered and dropped. */
  dropped: Candidate[];
  /** The route's fallback default was used. */
  fallback_used: boolean;
  /** no_gateway when no route candidate is usable. */
  error: string | null;
  /** The route rule says the country decides the price. */
  country_sensitive: boolean;
  /** The tags of the matched rules. */
  tags: string[];
  country: CountryResolution;
  /** The redacted context. */
  context: Record<string, Json>;
  steps: TraceStep[];
  /** No rules; routing behaves exactly as in 0.2. */
  legacy: boolean;
}

/** The candidates a routed checkout tries, in order. */
export function decisionRoute(d: Decision): Candidate[] {
  return d.candidates.filter((c) => c.role === RoleRoute);
}

/** The candidate for gateway. */
export function decisionCandidate(d: Decision, gatewayName: string): Candidate | null {
  return d.candidates.find((c) => c.gateway === gatewayName) ?? null;
}

/** The trace as JSON (the §5.7 shape). */
export function decisionTrace(d: Decision): Record<string, unknown> {
  return {
    rules_hash: d.rules_hash,
    context: d.context,
    country_resolution: d.country,
    steps: d.steps.map(traceStepJson),
    route: { rule: d.route_rule, fallback_used: d.fallback_used },
    candidates: d.candidates,
    dropped: d.dropped,
    error: d.error,
  };
}

/** The options of an evaluation. */
export interface EvaluateOptions {
  /** Records rules that weren't evaluated (disabled, after the first route match). */
  verbose?: boolean;
}

function intersect(existing: string[] | null, set: string[]): string[] {
  if (existing === null) return set;
  return existing.filter((item) => set.includes(item));
}

const lowerAll = (items: readonly string[]) => items.map(asciiLower);

/** Runs steps 1–3: match the rules against the context. */
export function planFor(rules: MergedRules, context: RoutingContext, now: Date, options: EvaluateOptions = {}): Plan {
  const country = contextResolveCountry(context);
  const plan: Plan = {
    rules_hash: mergedRulesHash(rules),
    legacy: mergedRulesIsLegacy(rules),
    route: { rule: null },
    default: rules.default,
    constraints: [],
    deny: dict(),
    allow_only: null,
    allow_methods: null,
    deny_methods: [],
    forced_currency: null,
    surcharge: null,
    markup_bps: null,
    country_sensitive: false,
    tags: [],
    country,
    context: contextRedacted(context),
    steps: [],
  };
  let constraintMarkup: number | null = null;
  let routeMarkup: number | null = null;
  let routed = false;
  const skip = (rule: Rule, kind: string, why: string) => {
    if (options.verbose) plan.steps.push({ rule: rule.id, kind, matched: false, skipped: why, conditions: [] });
  };
  for (const merged of rules.rules) {
    const rule = merged.rule;
    if (!rule.enabled) {
      skip(rule, rule.kind, 'disabled');
      continue;
    }
    if (rule.kind === KindRoute && routed) {
      skip(rule, 'route', 'earlier_route_matched');
      continue;
    }
    const conditions: TraceCondition[] = [];
    const matched = rule.when === null || matches(rule.when, context, country, now, conditions);
    plan.steps.push({ rule: rule.id, kind: rule.kind, matched, skipped: null, conditions });
    if (!matched) continue;
    const then = rule.then;
    plan.tags.push(...then.tags);
    if (rule.kind === KindConstrain) {
      plan.constraints.push(rule.id);
      for (const g of then.deny) if (!hasKey(plan.deny, g)) plan.deny[g] = rule.id;
      if (then.allow_only.length > 0) plan.allow_only = intersect(plan.allow_only, sortedSet(then.allow_only));
      if (then.methods !== null) plan.allow_methods = intersect(plan.allow_methods, sortedSet(lowerAll(then.methods)));
      plan.deny_methods = sortedSet([...plan.deny_methods, ...lowerAll(then.deny_methods)]);
      if (plan.forced_currency === null && then.currency !== null) {
        plan.forced_currency = { choice: then.currency, rule: rule.id };
      }
      if (plan.surcharge === null && then.surcharge !== null) plan.surcharge = [...then.surcharge];
      if (constraintMarkup === null) constraintMarkup = actionMarkup(then) ?? null;
    } else if (rule.kind === KindRoute) {
      routed = true;
      plan.route = {
        rule: {
          id: rule.id,
          gateways: [...then.gateways],
          currency: then.currency,
          fallback: then.fallback ?? FallbackNone,
          picker: then.picker ?? PickerListed,
        },
      };
      plan.country_sensitive = then.country_sensitive;
      routeMarkup = actionMarkup(then) ?? null;
    }
  }
  plan.markup_bps = constraintMarkup ?? routeMarkup;
  return plan;
}

/** Runs steps 4–6: filter the plan's candidates with the facts of the moment. */
export function refilter(plan: Plan, context: RoutingContext, facts: GatewayFacts): Decision {
  const decision: Decision = {
    rules_hash: plan.rules_hash,
    route_rule: null,
    constraints: [...plan.constraints],
    candidates: [],
    dropped: [],
    fallback_used: false,
    error: null,
    country_sensitive: plan.country_sensitive,
    tags: [...plan.tags],
    country: plan.country,
    context: plan.context,
    steps: [...plan.steps],
    legacy: plan.legacy,
  };
  let entries: RouteEntry[];
  let routeCurrency: CurrencyChoice | null = null;
  let fallback: Fallback = FallbackNone;
  let picker: Picker;
  const r = plan.route.rule;
  if (r) {
    decision.route_rule = r.id;
    entries = r.gateways;
    routeCurrency = r.currency;
    fallback = r.fallback;
    picker = r.picker;
  } else {
    [entries, picker] = defaultEntries(plan, facts);
  }
  const f = new Filter(plan, context, facts);
  f.run(entries, routeCurrency, picker, decision);
  if (!hasRoute(decision.candidates) && fallback === FallbackDefault) {
    decision.fallback_used = true;
    const fallbackDecision: Decision = { ...decision, candidates: [], dropped: [...decision.dropped] };
    const [defEntries, defPicker] = defaultEntries(plan, facts);
    f.run(defEntries, null, defPicker, fallbackDecision);
    decision.candidates = fallbackDecision.candidates;
    decision.dropped = fallbackDecision.dropped;
  }
  if (!hasRoute(decision.candidates)) decision.error = 'no_gateway';
  return decision;
}

const hasRoute = (candidates: readonly Candidate[]) => candidates.some((c) => c.role === RoleRoute);

/** Runs steps 1–6 in one go. */
export function evaluate(
  rules: MergedRules,
  context: RoutingContext,
  facts: GatewayFacts,
  now: Date,
  options: EvaluateOptions = {},
): Decision {
  return refilter(planFor(rules, context, now, options), context, facts);
}

function defaultEntries(plan: Plan, facts: GatewayFacts): [RouteEntry[], Picker] {
  const def = plan.default;
  const picker = def.picker ?? PickerListedThenConfigured;
  switch (def.use) {
    case UseSettingsRoute:
      return [facts.settings_route.map(newRouteEntry), picker];
    case UseGateways:
      return [def.gateways, picker];
  }
  return [[], picker];
}

class Filter {
  private readonly rates: RateTable;

  constructor(
    private readonly plan: Plan,
    private readonly context: RoutingContext,
    private readonly facts: GatewayFacts,
  ) {
    this.rates = new RateTable(...facts.rates);
  }

  run(entries: readonly RouteEntry[], routeCurrency: CurrencyChoice | null, picker: Picker, decision: Decision): void {
    const seen = new Set<string>();
    const all: { entry: RouteEntry; role: Role; currency: CurrencyChoice | null }[] = [];
    for (const entry of entries) {
      if (!seen.has(entry.gateway)) {
        seen.add(entry.gateway);
        all.push({ entry, role: RoleRoute, currency: entry.currency ?? routeCurrency });
      }
    }
    if (picker === PickerListedThenConfigured) {
      const names = Object.keys(this.facts.gateways);
      sortStrings(names);
      for (const name of names) {
        if (!seen.has(name)) {
          seen.add(name);
          all.push({ entry: newRouteEntry(name), role: RolePickerOnly, currency: null });
        }
      }
    }
    for (const it of all) {
      const candidate = this.candidate(it.entry, it.role, it.currency);
      if (candidate.available) decision.candidates.push(candidate);
      else decision.dropped.push(candidate);
    }
  }

  candidate(entry: RouteEntry, role: Role, entryCurrency: CurrencyChoice | null): Candidate {
    const base = this.context.amount;
    const plan = this.plan;
    const candidate: Candidate = {
      gateway: entry.gateway,
      role,
      methods: [],
      currency: base.currency,
      amount: null,
      rate: null,
      quote: null,
      label: entry.label,
      available: false,
      reason: null,
    };
    const drop = (reason: string): Candidate => {
      candidate.reason = reason;
      return candidate;
    };
    if (hasKey(plan.deny, entry.gateway)) return drop('denied_by:' + plan.deny[entry.gateway]);
    if (plan.allow_only !== null && !contains(plan.allow_only, entry.gateway)) return drop('not_in_allow_only');
    const fact = hasKey(this.facts.gateways, entry.gateway) ? this.facts.gateways[entry.gateway] : undefined;
    if (!fact || !fact.configured) return drop('not_configured');
    if (candidate.label === null) candidate.label = fact.label;
    if (!fact.enabled) return drop('disabled');
    if (fact.circuit_open) return drop('circuit_open');
    // The presentment currency: a constraint forces, else the entry, else the route, else base.
    let choice: CurrencyChoice = CurrencyBase;
    if (plan.forced_currency) choice = plan.forced_currency.choice;
    else if (entryCurrency !== null) choice = entryCurrency;
    let currency: string;
    if (choice === CurrencyBase) {
      currency = base.currency;
    } else if (choice === CurrencyLocal) {
      let local: string | undefined;
      if (plan.country.value !== null) local = gatewayFactsLocalCurrency(this.facts, plan.country.value);
      if (local !== undefined && gatewayFactTakes(fact, local)) currency = local;
      else if (entry.currency_fallback !== null) currency = asciiUpper(entry.currency_fallback);
      else if (local !== undefined) currency = local;
      else currency = base.currency;
    } else {
      currency = choice;
    }
    candidate.currency = currency;
    if (!gatewayFactTakes(fact, currency)) return drop('currency_unsupported:' + currency);
    // Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency, ∩ the
    // requested ones. A gateway with no known methods and no listed ones offers its own.
    const offered = lowerAll(fact.methods);
    const requested: string[] = [];
    for (const raw of this.context.methods) {
      const m = asciiLower(raw.trim());
      if (m !== '') requested.push(m);
    }
    const unknown = offered.length === 0 && entry.methods === null;
    let methods: string[];
    if (unknown) methods = [...requested];
    else if (entry.methods !== null) methods = lowerAll(entry.methods).filter((m) => offered.length === 0 || offered.includes(m));
    else methods = [...offered];
    if (plan.allow_methods !== null) {
      const allow = plan.allow_methods;
      methods = methods.filter((m) => allow.includes(m));
    }
    methods = methods.filter((m) => !plan.deny_methods.includes(m));
    methods = methods.filter((m) => {
      if (!hasKey(fact.method_currencies, m)) return true;
      return fact.method_currencies[m].some((c) => asciiEqualFold(c, currency));
    });
    if (requested.length > 0) methods = methods.filter((m) => requested.includes(m));
    if (methods.length === 0 && !(unknown && requested.length === 0)) return drop('method_unavailable');
    candidate.methods = methods;
    // The amount, converted once with the gateway's step.
    let to: string;
    try {
      to = parseCurrency(currency);
    } catch {
      return drop('currency_unsupported:' + currency);
    }
    const rate = this.rates.find(base.currency, to);
    if (rate === null) return drop('rate_not_found');
    let markup = 0;
    if (to !== base.currency) markup = plan.markup_bps ?? this.facts.fx.markup_bps;
    const rounding = this.facts.fx.rounding || HalfUp;
    let amount: Money;
    try {
      amount = convert(base, rate, rounding, markup, gatewayFactStep(fact, currency));
    } catch (error) {
      if (error instanceof FxError) return drop(error.code);
      throw error;
    }
    if (to !== base.currency) candidate.rate = rate;
    candidate.amount = amount;
    if (hasKey(fact.limits, currency)) {
      const limit = fact.limits[currency];
      const min = limitMin(limit);
      if (min !== null && amount.minor < min) return drop('below_minimum');
      const max = limitMax(limit);
      if (max !== null && amount.minor > max) return drop('above_maximum');
    }
    candidate.available = true;
    return candidate;
  }
}

/** Evaluates a condition tree, recording leaf outcomes. */
function matches(condition: Condition, context: RoutingContext, country: CountryResolution, now: Date, trace: TraceCondition[]): boolean {
  switch (condition.kind) {
    case CondAll:
      for (const child of condition.children) if (!matches(child, context, country, now, trace)) return false;
      return true;
    case CondAny:
      for (const child of condition.children) if (matches(child, context, country, now, trace)) return true;
      return false;
    case CondNot:
      if (condition.children.length === 0) return true;
      return !matches(condition.children[0], context, country, now, trace);
  }
  const leaf = condition.leaf;
  if (!leaf) return false;
  const actual = leaf.attr !== 'now' ? contextValue(context, leaf.attr, country) : null;
  const result = leafMatches(leaf, actual, now);
  const tc: TraceCondition = { attr: leaf.attr, op: leaf.op, actual: null, result };
  if (isRedactedAttribute(leaf.attr)) {
    // never recorded
  } else if (leaf.attr === 'now') {
    tc.actual = formatRfc3339Nano(now);
  } else if (actual !== null) {
    tc.actual = attrJson(actual);
  }
  trace.push(tc);
  return result;
}

/** A UTC instant as Go's RFC3339Nano (trailing zeros of the fraction trimmed). */
function formatRfc3339Nano(now: Date): string {
  const iso = now.toISOString();
  return iso.replace(/\.(\d*?)0*Z$/, (_m, digits: string) => (digits === '' ? 'Z' : `.${digits}Z`));
}

function attrJson(v: AttrValue): Json {
  switch (v.kind) {
    case 'bool':
      return v.flag;
    case 'set':
      return [...v.set];
    case 'money':
      return { minor: v.money.minor.toString(), currency: v.money.currency };
  }
  return v.text;
}

/** Normalises a rule operand the way the attribute is normalised. */
function operand(attribute: string, value: string): string {
  if (isCountryAttribute(attribute) || attribute === 'currency') return asciiUpper(value.trim());
  if (isLowercaseAttribute(attribute)) return asciiLower(value.trim());
  return value;
}

const disjoint = (a: readonly string[], b: readonly string[]) => !a.some((item) => b.includes(item));

/**
 * Evaluates one leaf. A missing attribute makes every operator false except missing (and any).
 */
function leafMatches(leaf: Leaf, actual: AttrValue | null, now: Date): boolean {
  switch (leaf.op) {
    case OpAny:
      return true;
    case OpMissing:
      return leaf.attr !== 'now' && actual === null;
    case OpTime:
      return timeMatches(leaf, now);
  }
  if (actual === null) return false;
  const values = sortedSet((leaf.values ?? []).map((v) => operand(leaf.attr, v)));
  const op = leaf.op;
  if (op === OpExists) return true;
  if ((op === OpEq || op === OpNe) && actual.kind === 'text') {
    const equal = typeof leaf.value === 'string' && operand(leaf.attr, leaf.value) === actual.text;
    return (op === OpEq) === equal;
  }
  if ((op === OpEq || op === OpNe) && actual.kind === 'bool') {
    const equal = typeof leaf.value === 'boolean' && leaf.value === actual.flag;
    return (op === OpEq) === equal;
  }
  if (op === OpIn && actual.kind === 'text') return values.includes(actual.text);
  if (op === OpNotIn && actual.kind === 'text') return !values.includes(actual.text);
  if ((op === OpIn || op === OpIntersects) && actual.kind === 'set') return !disjoint(actual.set, values);
  if ((op === OpNotIn || op === OpDisjoint) && actual.kind === 'set') return disjoint(actual.set, values);
  if (op === OpContainsAll && actual.kind === 'set') return values.every((v) => actual.set.includes(v));
  if (op === OpBetween && actual.kind === 'money') return between(leaf, actual.money);
  return false;
}

function between(leaf: Leaf, amount: Money): boolean {
  const code = amount.currency;
  for (const [spec, isMin] of [
    [leaf.min, true],
    [leaf.max, false],
  ] as const) {
    if (!spec) continue;
    if (!asciiEqualFold(spec.currency.trim(), code)) return false;
    const minor = moneySpecMinorUnits(spec);
    if (minor === undefined) return false;
    const inside = isMin ? amount.minor >= minor : amount.minor < minor;
    if (!inside) return false;
  }
  return true;
}

/** Go's strconv.ParseInt(text, 10, 32). */
function parseInt32(text: string): number | undefined {
  const v = parseInt64(text);
  if (v === undefined || v > 2147483647n || v < -2147483648n) return undefined;
  return Number(v);
}

function parseHHMM(text: string): number | undefined {
  const colon = text.indexOf(':');
  if (colon < 0) return undefined;
  const hours = parseInt32(text.slice(0, colon));
  const minutes = parseInt32(text.slice(colon + 1));
  if (hours === undefined || minutes === undefined) return undefined;
  if (hours < 0 || hours > 24 || minutes < 0 || minutes >= 60 || hours * 60 + minutes > 24 * 60) return undefined;
  return hours * 60 + minutes;
}

/** The day names, Sunday first. */
export const weekdayNames: readonly string[] = ['sun', 'mon', 'tue', 'wed', 'thu', 'fri', 'sat'];

const zones = new Map<string, Intl.DateTimeFormat | null>();

/**
 * A formatter in an IANA zone by name (the empty name and "Local", which Go would accept, are not
 * zones; offsets are not zone names either).
 */
function loadZone(name: string): Intl.DateTimeFormat | null {
  if (name === '' || name === 'Local' || !/^[A-Za-z][A-Za-z0-9_+\-/]*$/.test(name)) return null;
  let f = zones.get(name);
  if (f === undefined) {
    try {
      f = new Intl.DateTimeFormat('en-US', {
        timeZone: name,
        weekday: 'short',
        hour: '2-digit',
        minute: '2-digit',
        hourCycle: 'h23',
      });
    } catch {
      f = null;
    }
    zones.set(name, f);
  }
  return f;
}

/** Whether tz is a known IANA zone. */
export function isTimeZone(tz: string): boolean {
  return loadZone(tz) !== null;
}

function timeMatches(leaf: Leaf, now: Date): boolean {
  if (leaf.tz === null) return false;
  const zone = loadZone(leaf.tz);
  if (!zone) return false;
  const parts = zone.formatToParts(now);
  const part = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
  const weekday = weekdayNames.indexOf(asciiLower(part('weekday')).slice(0, 3));
  const minute = Number(part('hour')) * 60 + Number(part('minute'));
  let from = 0;
  let to = 24 * 60;
  if (leaf.from !== null) {
    const v = parseHHMM(leaf.from);
    if (v === undefined) return false;
    from = v;
  }
  if (leaf.to !== null) {
    const v = parseHHMM(leaf.to);
    if (v === undefined) return false;
    to = v;
  }
  const today = weekdayNames[weekday];
  const yesterday = weekdayNames[(weekday + 6) % 7];
  const dayListed = (day: string) => leaf.days === null || leaf.days.includes(day);
  if (from <= to) return dayListed(today) && minute >= from && minute < to;
  // Spans midnight: the window belongs to the day it starts.
  return (dayListed(today) && minute >= from) || (dayListed(yesterday) && minute < to);
}
