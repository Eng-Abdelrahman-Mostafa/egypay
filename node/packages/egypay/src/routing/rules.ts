/**
 * The rule model: a rule set of route and constrain rules, their conditions and actions, and a
 * builder for rules written in code.
 */
import { errConfig } from '../gateway/errors.js';
import type { Json } from '../gateway/json.js';
import { asciiUpper, byteLength } from './ascii.js';

/**
 * A rule set: rules plus what happens when no route rule matches. Its JSON form is
 * spec/schemas/routing-rule-set.schema.json; parsing is strict (unknown fields, missing required
 * fields and unknown enum values are errors).
 */
export interface RuleSet {
  /** Always "1". */
  version: string;
  /** The rules (and tenant patches), in source order. */
  rules: RuleEntry[];
  /** What happens when no route rule matches (null: the settings route). */
  default: DefaultRoute | null;
}

/** An empty rule set (0.2 behaviour). */
export function newRuleSet(): RuleSet {
  return { version: '1', rules: [], default: null };
}

/** The full rules (patches excluded). */
export function ruleSetFullRules(s: RuleSet): Rule[] {
  const out: Rule[] = [];
  for (const entry of s.rules) if (entry.rule) out.push(entry.rule);
  return out;
}

/** Runs the structural checks JSON Schema expresses and a typed parse can't; throws a config error. */
export function ruleSetCheckShape(s: RuleSet): void {
  if (s.version !== '1') {
    throw errConfig(`routing rules version \`${s.version}\` is not supported (expected "1")`);
  }
  for (const entry of s.rules) if (entry.rule) ruleCheckShape(entry.rule);
  if (s.default && s.default.use === UseGateways && s.default.gateways.length === 0) {
    throw errConfig('a `default` with `use: gateways` needs `gateways`');
  }
}

/** A rule, or a tenant's patch that only switches a rule of the same id on or off (exactly one is set). */
export interface RuleEntry {
  rule: Rule | null;
  patch: RulePatch | null;
}

/** The rule's (or patch's) id. */
export function ruleEntryId(e: RuleEntry): string {
  if (e.rule) return e.rule.id;
  if (e.patch) return e.patch.id;
  return '';
}

/** A tenant's switch for an inherited rule: {"id": "x", "enabled": false}. */
export interface RulePatch {
  id: string;
  enabled: boolean;
}

/** Route or constrain. */
export type RuleKind = 'route' | 'constrain';

/** Decides the ordered candidates; the first matching route rule wins. */
export const KindRoute: RuleKind = 'route';
/** Narrows them; every matching constraint applies. */
export const KindConstrain: RuleKind = 'constrain';

/** One rule. */
export interface Rule {
  /** Matches [a-z0-9][a-z0-9._-]{0,63}. */
  id: string;
  description: string | null;
  kind: RuleKind;
  /** Higher runs first (an integer, written as a string in JSON). */
  priority: bigint;
  /** Whether it applies (default true). */
  enabled: boolean;
  /** On a central rule: tenants can't override or disable it, and it sorts before theirs. */
  locked: boolean;
  /** When it matches (null: always). */
  when: Condition | null;
  /** What it does. */
  then: Action;
}

/** An enabled rule of kind with no condition and no action. */
export function newRule(id: string, kind: RuleKind): Rule {
  return { id, description: null, kind, priority: 0n, enabled: true, locked: false, when: null, then: newAction() };
}

/** Runs the rule's structural checks; throws a config error. */
export function ruleCheckShape(r: Rule): void {
  if (!isRuleId(r.id)) {
    throw errConfig(`routing rule id \`${r.id}\` must match [a-z0-9][a-z0-9._-]{0,63}`);
  }
  const then = r.then;
  const names = [...then.gateways.map((e) => e.gateway), ...then.deny, ...then.allow_only];
  for (const name of names) {
    if (!isGatewayName(name)) throw errConfig(`rule \`${r.id}\`: \`${name}\` is not a gateway name`);
  }
  switch (r.kind) {
    case KindRoute:
      if (then.gateways.length === 0) throw errConfig(`route rule \`${r.id}\` needs \`then.gateways\``);
      if (then.deny.length > 0 || then.allow_only.length > 0 || then.deny_methods.length > 0 || then.surcharge !== null) {
        throw errConfig(
          `route rule \`${r.id}\` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)`,
        );
      }
      break;
    case KindConstrain:
      if (then.gateways.length > 0 || then.fallback !== null || then.picker !== null) {
        throw errConfig(`constrain rule \`${r.id}\` can't use gateways, fallback or picker (use a route rule)`);
      }
      break;
  }
  if (r.when) conditionCheckShape(r.when);
}

const isLowerDigit = (c: string) => (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');

/** Whether id is a rule id. */
export function isRuleId(id: string): boolean {
  if (id === '' || byteLength(id) > 64 || !isLowerDigit(id[0])) return false;
  for (let i = 1; i < id.length; i++) {
    const c = id[i];
    if (!isLowerDigit(c) && c !== '.' && c !== '_' && c !== '-') return false;
  }
  return true;
}

/** Whether name is a gateway (config) name. */
export function isGatewayName(name: string): boolean {
  if (name === '' || byteLength(name) > 64 || !isLowerDigit(name[0])) return false;
  for (let i = 1; i < name.length; i++) {
    const c = name[i];
    if (!isLowerDigit(c) && c !== '_' && c !== '-') return false;
  }
  return true;
}

/** The kind of a condition node. */
export type ConditionKind = 'leaf' | 'all' | 'any' | 'not';

/** One comparison. */
export const CondLeaf: ConditionKind = 'leaf';
/** Holds when every child holds (all: [] is true). */
export const CondAll: ConditionKind = 'all';
/** Holds when at least one child holds (any: [] is false). */
export const CondAny: ConditionKind = 'any';
/** Holds when its one child doesn't (after the missing-attribute rule applied to it). */
export const CondNot: ConditionKind = 'not';

/** A condition tree: all, any, not, or a leaf. */
export interface Condition {
  kind: ConditionKind;
  /** Children of all / any, or the one child of not. */
  children: Condition[];
  /** The comparison of a leaf node. */
  leaf: Leaf | null;
}

/** A condition that holds when every child holds. */
export function all(...children: Condition[]): Condition {
  return { kind: CondAll, children: [...children], leaf: null };
}

/** A condition that holds when one child holds. */
export function anyOf(...children: Condition[]): Condition {
  return { kind: CondAny, children: [...children], leaf: null };
}

/** A condition that holds when child doesn't. */
export function not(child: Condition): Condition {
  return { kind: CondNot, children: [child], leaf: null };
}

function conditionCheckShape(c: Condition): void {
  if (c.kind === CondLeaf) {
    if (c.leaf) leafCheckShape(c.leaf);
    return;
  }
  for (const child of c.children) conditionCheckShape(child);
}

/** A comparison operator. */
export type Op =
  | 'eq'
  | 'ne'
  | 'in'
  | 'not_in'
  | 'intersects'
  | 'disjoint'
  | 'contains_all'
  | 'between'
  | 'exists'
  | 'missing'
  | 'any'
  | 'time';

/** Equal. */
export const OpEq: Op = 'eq';
/** Present and not equal. */
export const OpNe: Op = 'ne';
/** The value is in values. */
export const OpIn: Op = 'in';
/** Present and not in values. */
export const OpNotIn: Op = 'not_in';
/** The set shares an element with values. */
export const OpIntersects: Op = 'intersects';
/** Present and shares none. */
export const OpDisjoint: Op = 'disjoint';
/** The set holds every one of values. */
export const OpContainsAll: Op = 'contains_all';
/** min ≤ amount < max, same currency only. */
export const OpBetween: Op = 'between';
/** The attribute has a value. */
export const OpExists: Op = 'exists';
/** The attribute has no value (the only operator true for a missing attribute). */
export const OpMissing: Op = 'missing';
/** Always true. */
export const OpAny: Op = 'any';
/** Now in a weekly window. */
export const OpTime: Op = 'time';

/** The operator wire names. */
export const Operators: readonly Op[] = [
  OpEq,
  OpNe,
  OpIn,
  OpNotIn,
  OpIntersects,
  OpDisjoint,
  OpContainsAll,
  OpBetween,
  OpExists,
  OpMissing,
  OpAny,
  OpTime,
];

/** Whether text is an operator. */
export function isOp(text: string): text is Op {
  return (Operators as readonly string[]).includes(text);
}

/**
 * A comparison of one context attribute. Optional lists are null when absent (an empty list is
 * present and empty).
 */
export interface Leaf {
  /** The attribute (customer.country, amount, metadata.<key>, …). */
  attr: string;
  op: Op;
  /** For eq / ne: a string or a boolean (null: absent). */
  value: Json | null;
  /** For in, not_in, intersects, disjoint, contains_all. */
  values: string[] | null;
  /** For between (inclusive). */
  min: MoneySpec | null;
  /** For between (exclusive). */
  max: MoneySpec | null;
  /** For time: mon … sun. */
  days: string[] | null;
  /** For time: HH:MM, inclusive. */
  from: string | null;
  /** For time: HH:MM, exclusive (before from: the window spans midnight). */
  to: string | null;
  /** For time: an IANA zone. */
  tz: string | null;
}

/** A leaf with only an attribute and an operator. */
export function newLeaf(attr: string, op: Op): Leaf {
  return { attr, op, value: null, values: null, min: null, max: null, days: null, from: null, to: null, tz: null };
}

function leafCheckShape(l: Leaf): void {
  const bad = (what: string) => errConfig(`condition on \`${l.attr}\` with \`${l.op}\`: ${what}`);
  switch (l.op) {
    case OpEq:
    case OpNe:
      if (typeof l.value !== 'string' && typeof l.value !== 'boolean') throw bad('needs a string or boolean `value`');
      break;
    case OpIn:
    case OpNotIn:
    case OpIntersects:
    case OpDisjoint:
    case OpContainsAll:
      if (!l.values || l.values.length === 0) throw bad('needs a non-empty `values`');
      break;
    case OpBetween:
      if (!l.min && !l.max) throw bad('needs `min` or `max`');
      break;
    case OpTime:
      if (l.tz === null) throw bad('needs `tz`');
      if (l.attr !== 'now') throw bad('applies only to `now`');
      break;
  }
}

/** An amount in a rule: minor units as a decimal string, and the currency. */
export interface MoneySpec {
  minor: string;
  currency: string;
}

/** Minor units of currency. */
export function newMoneySpec(minor: bigint | number, currency: string): MoneySpec {
  return { minor: BigInt(minor).toString(), currency };
}

const I64_MAX = 2n ** 63n - 1n;

/** The amount, when well-formed (digits only). */
export function moneySpecMinorUnits(m: MoneySpec): bigint | undefined {
  const text = m.minor.trim();
  if (text === '' || !/^[0-9]+$/.test(text)) return undefined;
  const v = BigInt(text);
  return v > I64_MAX ? undefined : v;
}

/** What a rule does. Optional lists are null when absent. */
export interface Action {
  /** Route: the ordered gateways. */
  gateways: RouteEntry[];
  /** Route: when every listed gateway is unavailable, fail (none, default) or continue with the default route. */
  fallback: Fallback | null;
  /** Route: what the picker shows (listed, default for rules; listed_then_configured). */
  picker: Picker | null;
  /** Route (default for entries) or constrain (forces): base, local or an ISO code. */
  currency: CurrencyChoice | null;
  /** Constrain: gateways removed. */
  deny: string[];
  /** Constrain: only these gateways remain. */
  allow_only: string[];
  /** Constrain: method allow-list (intersected with the entries'); null: absent. */
  methods: string[] | null;
  /** Constrain: methods removed. */
  deny_methods: string[];
  /** Constrain: replaces the fee schedule's surcharge rules (empty: no surcharge; null: absent). */
  surcharge: SurchargeSpec[] | null;
  /** Route: the routed country decides the price, so a payer from another country is flagged for review. */
  country_sensitive: boolean;
  /** Route or constrain: an FX spread in basis points for conversions this rule causes. */
  markup_bps: string | null;
  /** Labels copied into the decision. */
  tags: string[];
}

/** An action that does nothing. */
export function newAction(): Action {
  return {
    gateways: [],
    fallback: null,
    picker: null,
    currency: null,
    deny: [],
    allow_only: [],
    methods: null,
    deny_methods: [],
    surcharge: null,
    country_sensitive: false,
    markup_bps: null,
    tags: [],
  };
}

/** The markup, when set and well-formed. */
export function actionMarkup(a: Action): number | undefined {
  if (a.markup_bps === null) return undefined;
  return parseU32(a.markup_bps);
}

/** Parses like Rust's u32 FromStr: an optional '+' and ASCII digits. */
export function parseU32(input: string): number | undefined {
  const text = input.startsWith('+') ? input.slice(1) : input;
  if (text === '' || !/^[0-9]+$/.test(text)) return undefined;
  const v = BigInt(text);
  return v > 0xffffffffn ? undefined : Number(v);
}

/** One gateway of a route. */
export interface RouteEntry {
  /** The gateway (driver config name). */
  gateway: string;
  /** The method kinds offered through it (null: the gateway's own). */
  methods: string[] | null;
  /** The presentment currency. */
  currency: CurrencyChoice | null;
  /** With currency local: what to use when the gateway doesn't take the local currency. */
  currency_fallback: string | null;
  /** The display name in the picker. */
  label: string | null;
}

/** A gateway with its defaults. */
export function newRouteEntry(gatewayName: string): RouteEntry {
  return { gateway: gatewayName, methods: null, currency: null, currency_fallback: null, label: null };
}

/** Offers only these method kinds. */
export function routeEntryWithMethods(e: RouteEntry, ...methods: string[]): RouteEntry {
  return { ...e, methods: [...methods] };
}

/** Presents in currency (base, local, or an ISO code). */
export function routeEntryWithCurrency(e: RouteEntry, currency: string): RouteEntry {
  return { ...e, currency: parseCurrencyChoice(currency) };
}

/** With local: the currency used when the gateway doesn't take the local one. */
export function routeEntryWithCurrencyFallback(e: RouteEntry, currency: string): RouteEntry {
  return { ...e, currency_fallback: currency };
}

/** Sets the picker label. */
export function routeEntryWithLabel(e: RouteEntry, label: string): RouteEntry {
  return { ...e, label };
}

/** base, local or an ISO 4217 code (upper-cased). */
export type CurrencyChoice = string;

/** The intent's currency: no conversion. */
export const CurrencyBase: CurrencyChoice = 'base';
/** The currency of the customer's country (falls back to currency_fallback). */
export const CurrencyLocal: CurrencyChoice = 'local';

/** Parses base, local or a code (trimmed and upper-cased). */
export function parseCurrencyChoice(text: string): CurrencyChoice {
  if (text === 'base') return CurrencyBase;
  if (text === 'local') return CurrencyLocal;
  return asciiUpper(text.trim());
}

/** The ISO code, when the choice is one. */
export function currencyChoiceCode(c: CurrencyChoice): string | undefined {
  return c === CurrencyBase || c === CurrencyLocal ? undefined : c;
}

/** None or default. */
export type Fallback = 'none' | 'default';

/** Fails with no_gateway. */
export const FallbackNone: Fallback = 'none';
/** Continues with the default route. */
export const FallbackDefault: Fallback = 'default';

/** What the picker shows for a route. */
export type Picker = 'listed' | 'listed_then_configured';

/** Exactly the listed gateways. */
export const PickerListed: Picker = 'listed';
/** The listed gateways, then every other configured gateway in the base currency (0.2). */
export const PickerListedThenConfigured: Picker = 'listed_then_configured';

/** A surcharge rule inside a constraint (amounts name their currency). */
export interface SurchargeSpec {
  name: string | null;
  /** Basis points of the amount. */
  bps: string | null;
  fixed: MoneySpec | null;
  min: MoneySpec | null;
  max: MoneySpec | null;
  /** Restricts it to this gateway. */
  gateway: string | null;
  /** Restricts it to this method kind. */
  method: string | null;
  /** Restricts it to this presentment currency. */
  currency: string | null;
}

/** An empty surcharge rule. */
export function newSurchargeSpec(): SurchargeSpec {
  return { name: null, bps: null, fixed: null, min: null, max: null, gateway: null, method: null, currency: null };
}

/** What the default route is. */
export type DefaultUse = 'settings_route' | 'gateways' | 'none';

/** The owner's egypay.route setting, else EGYPAY_ROUTE, else the default gateway (0.2). */
export const UseSettingsRoute: DefaultUse = 'settings_route';
/** An explicit list. */
export const UseGateways: DefaultUse = 'gateways';
/** No gateway: no_gateway. */
export const UseNone: DefaultUse = 'none';

/** The rule set's default route. */
export interface DefaultRoute {
  /** settings_route (0.2), gateways or none. */
  use: DefaultUse;
  /** With use gateways. */
  gateways: RouteEntry[];
  /** What the picker shows (null: listed_then_configured). */
  picker: Picker | null;
}

/** The settings route. */
export function newDefaultRoute(): DefaultRoute {
  return { use: UseSettingsRoute, gateways: [], picker: null };
}

// ---- builder ----------------------------------------------------------------------------------

/** Builds a leaf condition on one attribute. */
export class AttrBuilder {
  constructor(private readonly attribute: string) {}

  private leaf(op: Op, fields: Partial<Leaf> = {}): Condition {
    return { kind: CondLeaf, children: [], leaf: { ...newLeaf(this.attribute, op), ...fields } };
  }

  /** Equal to a string. */
  eq(value: string): Condition {
    return this.leaf(OpEq, { value });
  }

  /** Equal to a boolean. */
  is(value: boolean): Condition {
    return this.leaf(OpEq, { value });
  }

  /** Present and not equal. */
  ne(value: string): Condition {
    return this.leaf(OpNe, { value });
  }

  /** One of values. */
  oneOf(...values: string[]): Condition {
    return this.leaf(OpIn, { values: [...values] });
  }

  /** Present and none of values. */
  notIn(...values: string[]): Condition {
    return this.leaf(OpNotIn, { values: [...values] });
  }

  /** A set sharing an element with values. */
  intersects(...values: string[]): Condition {
    return this.leaf(OpIntersects, { values: [...values] });
  }

  /** min ≤ amount < max (either bound optional; same currency only). */
  between(min: MoneySpec | null, max: MoneySpec | null): Condition {
    return this.leaf(OpBetween, { min, max });
  }

  /** Has a value. */
  exists(): Condition {
    return this.leaf(OpExists);
  }

  /** Has no value. */
  missing(): Condition {
    return this.leaf(OpMissing);
  }
}

/** Starts a leaf condition on attribute. */
export function attr(attribute: string): AttrBuilder {
  return new AttrBuilder(attribute);
}

/** Builds a RuleSet in code. */
export class RuleSetBuilder {
  private readonly rules: RuleEntry[] = [];
  private def: DefaultRoute | null = null;

  /** Adds a route rule. */
  route(id: string, build?: (b: RuleBuilder) => void): this {
    return this.add(id, KindRoute, build);
  }

  /** Adds a constrain rule. */
  constrain(id: string, build?: (b: RuleBuilder) => void): this {
    return this.add(id, KindConstrain, build);
  }

  private add(id: string, kind: RuleKind, build?: (b: RuleBuilder) => void): this {
    const rule = newRule(id, kind);
    if (build) build(new RuleBuilder(rule));
    this.rules.push({ rule, patch: null });
    return this;
  }

  /** Adds a rule as it is. */
  rule(rule: Rule): this {
    this.rules.push({ rule, patch: null });
    return this;
  }

  /** Sets the default route. */
  defaultRoute(def: DefaultRoute): this {
    this.def = def;
    return this;
  }

  /** The rule set; throws a config error when a rule is malformed. */
  build(): RuleSet {
    const set: RuleSet = { version: '1', rules: [...this.rules], default: this.def };
    ruleSetCheckShape(set);
    return set;
  }
}

/** Starts building a rule set. */
export function newRuleSetBuilder(): RuleSetBuilder {
  return new RuleSetBuilder();
}

/** Builds one rule. */
export class RuleBuilder {
  constructor(private readonly target: Rule) {}

  /** Sets the priority (higher runs first). */
  priority(priority: bigint | number): this {
    this.target.priority = BigInt(priority);
    return this;
  }

  /** Sets the condition. */
  when(condition: Condition): this {
    this.target.when = condition;
    return this;
  }

  /** Sets the description. */
  description(text: string): this {
    this.target.description = text;
    return this;
  }

  /** Locks the rule (central rules only). */
  locked(): this {
    this.target.locked = true;
    return this;
  }

  /** Adds a gateway to a route. */
  gateway(entry: RouteEntry): this {
    this.target.then.gateways.push(entry);
    return this;
  }

  /** Sets the fallback of a route. */
  fallback(fallback: Fallback): this {
    this.target.then.fallback = fallback;
    return this;
  }

  /** Sets the picker of a route. */
  picker(picker: Picker): this {
    this.target.then.picker = picker;
    return this;
  }

  /** Sets the currency (route default, or forced by a constraint). */
  currency(currency: string): this {
    this.target.then.currency = parseCurrencyChoice(currency);
    return this;
  }

  /** Removes gateways. */
  deny(...gateways: string[]): this {
    this.target.then.deny = [...gateways];
    return this;
  }

  /** Keeps only these gateways. */
  allowOnly(...gateways: string[]): this {
    this.target.then.allow_only = [...gateways];
    return this;
  }

  /** Removes methods. */
  denyMethods(...methods: string[]): this {
    this.target.then.deny_methods = [...methods];
    return this;
  }

  /** Allows only these methods. */
  methods(...methods: string[]): this {
    this.target.then.methods = [...methods];
    return this;
  }

  /** Sets an FX spread for this rule's conversions. */
  markupBps(bps: number): this {
    this.target.then.markup_bps = String(bps);
    return this;
  }

  /** Flags a payer from another country for review. */
  countrySensitive(): this {
    this.target.then.country_sensitive = true;
    return this;
  }

  /** Adds tags. */
  tags(...tags: string[]): this {
    this.target.then.tags = [...tags];
    return this;
  }
}
