/**
 * The rule model's JSON. It is decoded by hand from generic values so it is exactly as strict as
 * the schema: unknown fields, missing required fields, null where a value is required, wrong
 * types and unknown enum values are all errors. Optional fields accept null as absent.
 */
import { errConfig } from '../gateway/errors.js';
import { JsonNumber, decodeJson, isObject, toValue, type Json } from '../gateway/json.js';
import { hasKey, parseInt64, sortStrings } from './ascii.js';
import {
  CondAll,
  CondAny,
  CondLeaf,
  CondNot,
  FallbackDefault,
  FallbackNone,
  KindConstrain,
  KindRoute,
  Operators,
  PickerListed,
  PickerListedThenConfigured,
  UseGateways,
  UseNone,
  UseSettingsRoute,
  currencyChoiceCode,
  newAction,
  newDefaultRoute,
  newLeaf,
  newRule,
  newSurchargeSpec,
  parseCurrencyChoice,
  ruleSetCheckShape,
  type Action,
  type Condition,
  type CurrencyChoice,
  type DefaultRoute,
  type Leaf,
  type MoneySpec,
  type RouteEntry,
  type Rule,
  type RuleEntry,
  type RuleSet,
  type SurchargeSpec,
} from './rules.js';

type Obj = Record<string, unknown>;

/** A decode error (the message names the field). */
export class RulesDecodeError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'RulesDecodeError';
  }
}

const fail = (message: string) => new RulesDecodeError(message);

/** A JSON object with the name used in error messages. */
export class JsonFields {
  constructor(
    readonly m: Obj,
    public what: string,
  ) {}

  /** Rejects keys outside allowed. */
  only(...allowed: string[]): void {
    for (const key of Object.keys(this.m)) {
      if (!allowed.includes(key)) throw fail(`${this.what}: unknown field \`${key}\``);
    }
  }

  has(key: string): boolean {
    return hasKey(this.m, key);
  }

  /** The value of an optional field (absent or null: undefined). */
  present(key: string): unknown {
    if (!this.has(key)) return undefined;
    const v = this.m[key];
    return v === null || v === undefined ? undefined : v;
  }

  str(key: string): string {
    if (!this.has(key)) throw fail(`${this.what}: missing field \`${key}\``);
    const v = this.m[key];
    if (typeof v !== 'string') throw fail(`${this.what}: \`${key}\` must be a string`);
    return v;
  }

  optStr(key: string): string | null {
    const v = this.present(key);
    if (v === undefined) return null;
    if (typeof v !== 'string') throw fail(`${this.what}: \`${key}\` must be a string`);
    return v;
  }

  boolOr(key: string, def: boolean): boolean {
    if (!this.has(key)) return def;
    const v = this.m[key];
    if (typeof v !== 'boolean') throw fail(`${this.what}: \`${key}\` must be a boolean`);
    return v;
  }

  /** A defaulted list: absent is empty, null is an error. */
  strs(key: string): string[] {
    if (!this.has(key)) return [];
    return stringList(this.m[key], `${this.what}.${key}`);
  }

  /** An optional list: absent or null is null, otherwise a list. */
  optStrs(key: string): string[] | null {
    const v = this.present(key);
    if (v === undefined) return null;
    return stringList(v, `${this.what}.${key}`);
  }
}

/** value as an object, or an error naming what. */
export function asObject(value: unknown, what: string): JsonFields {
  if (!isObject(value)) throw fail(`${what} must be an object`);
  return new JsonFields(value as Obj, what);
}

function stringList(v: unknown, what: string): string[] {
  if (!Array.isArray(v)) throw fail(`${what} must be an array`);
  return v.map((item) => {
    if (typeof item !== 'string') throw fail(`${what} must hold strings`);
    return item;
  });
}

/** A required enum field. */
export function enumOf<T extends string>(o: JsonFields, key: string, allowed: readonly T[]): T {
  const s = o.str(key);
  for (const a of allowed) if (s === a) return a;
  throw fail(`${o.what}: unknown variant \`${s}\` for \`${key}\``);
}

/** An optional enum field. */
export function optEnum<T extends string>(o: JsonFields, key: string, allowed: readonly T[]): T | null {
  if (o.present(key) === undefined) return null;
  return enumOf(o, key, allowed);
}

/** Parses a rule set from a generic JSON value strictly (without the shape checks). */
export function decodeRuleSet(value: unknown): RuleSet {
  const o = asObject(value, 'rule set');
  o.only('version', 'rules', 'default');
  const version = o.str('version');
  if (!o.has('rules')) throw fail('rule set: missing field `rules`');
  const items = o.m.rules;
  if (!Array.isArray(items)) throw fail('rule set: `rules` must be an array');
  const rules = items.map(decodeRuleEntry);
  const d = o.present('default');
  return { version, rules, default: d === undefined ? null : decodeDefaultRoute(d) };
}

/** Parses a rule or a patch. */
export function decodeRuleEntry(value: unknown): RuleEntry {
  const isObj = isObject(value);
  let patch = isObj;
  if (isObj) {
    for (const key of Object.keys(value)) if (key !== 'id' && key !== 'enabled') patch = false;
  }
  if (patch) {
    const o = new JsonFields(value as Obj, 'rule patch');
    const id = o.str('id');
    if (!o.has('enabled')) throw fail('rule patch: missing field `enabled`');
    const enabled = o.boolOr('enabled', false);
    return { rule: null, patch: { id, enabled } };
  }
  return { rule: decodeRule(value), patch: null };
}

/** Parses a rule strictly. */
export function decodeRule(value: unknown): Rule {
  const o = asObject(value, 'rule');
  o.only('id', 'description', 'kind', 'priority', 'enabled', 'locked', 'when', 'then');
  const id = o.str('id');
  o.what = 'rule `' + id + '`';
  const description = o.optStr('description');
  const kind = enumOf(o, 'kind', [KindRoute, KindConstrain]);
  const r = newRule(id, kind);
  r.description = description;
  if (o.has('priority')) {
    try {
      r.priority = decodeIntString(o.m.priority);
    } catch (error) {
      throw fail(`${o.what}: ${(error as Error).message}`);
    }
  }
  r.enabled = o.boolOr('enabled', true);
  r.locked = o.boolOr('locked', false);
  const when = o.present('when');
  if (when !== undefined) r.when = decodeCondition(when);
  if (!o.has('then')) throw fail(`${o.what}: missing field \`then\``);
  r.then = decodeAction(o.m.then);
  return r;
}

/** An integer written as a decimal string (numbers accepted). */
function decodeIntString(v: unknown): bigint {
  if (typeof v === 'string') {
    const n = parseInt64(v);
    if (n === undefined) throw fail(`\`${v}\` is not an integer`);
    return n;
  }
  if (v instanceof JsonNumber || typeof v === 'number' || typeof v === 'bigint') {
    const n = parseInt64(v instanceof JsonNumber ? v.text : String(v));
    if (n === undefined) throw fail('priority must be an integer');
    return n;
  }
  throw fail('priority must be an integer string');
}

/** Parses a condition strictly. */
export function decodeCondition(value: unknown): Condition {
  if (!isObject(value)) throw fail('a condition must be an object');
  const m = value as Obj;
  const keys = Object.keys(m);
  const only = (key: string) => keys.length === 1 && hasKey(m, key);
  if (only('all') || only('any')) {
    const isAny = hasKey(m, 'any');
    const kind = isAny ? CondAny : CondAll;
    const key = isAny ? 'any' : 'all';
    const items = m[key];
    if (!Array.isArray(items)) throw fail(`\`${key}\` must be an array of conditions`);
    return { kind, children: items.map(decodeCondition), leaf: null };
  }
  if (only('not')) return { kind: CondNot, children: [decodeCondition(m.not)], leaf: null };
  return { kind: CondLeaf, children: [], leaf: decodeLeaf(m) };
}

/** Parses a leaf condition strictly. */
export function decodeLeaf(m: Obj): Leaf {
  const o = new JsonFields(m, 'condition');
  o.only('attr', 'op', 'value', 'values', 'min', 'max', 'days', 'from', 'to', 'tz');
  const l = newLeaf(o.str('attr'), enumOf(o, 'op', Operators));
  const value = o.present('value');
  if (value !== undefined) l.value = value as Json;
  l.values = o.optStrs('values');
  l.min = decodeOptMoneySpec(o, 'min');
  l.max = decodeOptMoneySpec(o, 'max');
  l.days = o.optStrs('days');
  l.from = o.optStr('from');
  l.to = o.optStr('to');
  l.tz = o.optStr('tz');
  return l;
}

function decodeOptMoneySpec(o: JsonFields, key: string): MoneySpec | null {
  const v = o.present(key);
  if (v === undefined) return null;
  const m = asObject(v, `${o.what}.${key}`);
  m.only('minor', 'currency');
  return { minor: m.str('minor'), currency: m.str('currency') };
}

/** Parses an amount strictly ({"minor", "currency"}, both strings). */
export function decodeMoneySpec(value: unknown): MoneySpec {
  const spec = decodeOptMoneySpec(new JsonFields({ amount: value }, 'money'), 'amount');
  if (!spec) throw fail('money: expected an object');
  return spec;
}

/** An optional currency choice field (base, local or a three-letter code). */
export function decodeCurrencyChoice(o: JsonFields, key: string): CurrencyChoice | null {
  const text = o.optStr(key);
  if (text === null) return null;
  const choice = parseCurrencyChoice(text);
  const code = currencyChoiceCode(choice);
  if (code !== undefined && !isAlpha3(code)) throw fail(`\`${text}\` is not \`base\`, \`local\` or a currency code`);
  return choice;
}

/** Whether code is three ASCII letters. */
export function isAlpha3(code: string): boolean {
  return /^[A-Za-z]{3}$/.test(code);
}

/** Parses an action strictly. */
export function decodeAction(value: unknown): Action {
  const o = asObject(value, 'then');
  o.only(
    'gateways',
    'fallback',
    'picker',
    'currency',
    'deny',
    'allow_only',
    'methods',
    'deny_methods',
    'surcharge',
    'country_sensitive',
    'markup_bps',
    'tags',
  );
  const a = newAction();
  if (o.has('gateways')) a.gateways = decodeRouteEntries(o.m.gateways);
  a.fallback = optEnum(o, 'fallback', [FallbackNone, FallbackDefault]);
  a.picker = optEnum(o, 'picker', [PickerListed, PickerListedThenConfigured]);
  a.currency = decodeCurrencyChoice(o, 'currency');
  a.deny = o.strs('deny');
  a.allow_only = o.strs('allow_only');
  a.methods = o.optStrs('methods');
  a.deny_methods = o.strs('deny_methods');
  const surcharge = o.present('surcharge');
  if (surcharge !== undefined) {
    if (!Array.isArray(surcharge)) throw fail('`surcharge` must be an array');
    a.surcharge = surcharge.map(decodeSurcharge);
  }
  a.country_sensitive = o.boolOr('country_sensitive', false);
  a.markup_bps = o.optStr('markup_bps');
  a.tags = o.strs('tags');
  return a;
}

/** Parses a list of route entries strictly. */
export function decodeRouteEntries(v: unknown): RouteEntry[] {
  if (!Array.isArray(v)) throw fail('`gateways` must be an array');
  return v.map((item) => {
    const o = asObject(item, 'route entry');
    o.only('gateway', 'methods', 'currency', 'currency_fallback', 'label');
    return {
      gateway: o.str('gateway'),
      methods: o.optStrs('methods'),
      currency: decodeCurrencyChoice(o, 'currency'),
      currency_fallback: o.optStr('currency_fallback'),
      label: o.optStr('label'),
    };
  });
}

/** Parses a surcharge rule strictly. */
export function decodeSurcharge(v: unknown): SurchargeSpec {
  const o = asObject(v, 'surcharge');
  o.only('name', 'bps', 'fixed', 'min', 'max', 'gateway', 'method', 'currency');
  const s = newSurchargeSpec();
  s.name = o.optStr('name');
  s.bps = o.optStr('bps');
  s.gateway = o.optStr('gateway');
  s.method = o.optStr('method');
  s.currency = o.optStr('currency');
  s.fixed = decodeOptMoneySpec(o, 'fixed');
  s.min = decodeOptMoneySpec(o, 'min');
  s.max = decodeOptMoneySpec(o, 'max');
  return s;
}

/** Parses a default route strictly. */
export function decodeDefaultRoute(v: unknown): DefaultRoute {
  const o = asObject(v, 'default');
  o.only('use', 'gateways', 'picker');
  const d = newDefaultRoute();
  if (o.has('use')) d.use = enumOf(o, 'use', [UseSettingsRoute, UseGateways, UseNone]);
  if (o.has('gateways')) d.gateways = decodeRouteEntries(o.m.gateways);
  d.picker = optEnum(o, 'picker', [PickerListed, PickerListedThenConfigured]);
  return d;
}

/** Parses a rule set from JSON text and checks its shape; a config error when it doesn't match the schema. */
export function parseRuleSet(text: Uint8Array | string): RuleSet {
  let value: Json;
  try {
    value = decodeJson(text);
  } catch (error) {
    throw errConfig(`invalid routing rules: ${(error as Error).message}`);
  }
  return ruleSetFromValue(value);
}

/** Parses a rule set from a generic JSON value and checks its shape. */
export function ruleSetFromValue(value: unknown): RuleSet {
  let set: RuleSet;
  try {
    set = decodeRuleSet(value);
  } catch (error) {
    if (!(error instanceof RulesDecodeError)) throw error;
    throw errConfig(`invalid routing rules: ${error.message}`);
  }
  ruleSetCheckShape(set);
  return set;
}

// ---- encoding ---------------------------------------------------------------------------------

type JsonValue = Record<string, unknown>;

/**
 * The rule set as a generic JSON value (the shape the decoder reads: optional fields omitted when
 * absent, empty lists omitted where the schema defaults them, priority as a string).
 */
export function ruleSetJsonValue(s: RuleSet): JsonValue {
  const out: JsonValue = { version: s.version, rules: s.rules.map(ruleEntryJsonValue) };
  if (s.default) out.default = defaultRouteJsonValue(s.default);
  return out;
}

/** The entry as a generic JSON value. */
export function ruleEntryJsonValue(e: RuleEntry): JsonValue {
  if (e.patch) return { id: e.patch.id, enabled: e.patch.enabled };
  if (e.rule) return ruleJsonValue(e.rule);
  return {};
}

/** The rule as a generic JSON value. */
export function ruleJsonValue(r: Rule): JsonValue {
  const out: JsonValue = {
    id: r.id,
    kind: r.kind,
    priority: r.priority.toString(),
    enabled: r.enabled,
    locked: r.locked,
    then: actionJsonValue(r.then),
  };
  if (r.description !== null) out.description = r.description;
  if (r.when) out.when = conditionJsonValue(r.when);
  return out;
}

/** The condition as a generic JSON value. */
export function conditionJsonValue(c: Condition): JsonValue {
  switch (c.kind) {
    case CondAll:
      return { all: c.children.map(conditionJsonValue) };
    case CondAny:
      return { any: c.children.map(conditionJsonValue) };
    case CondNot:
      return { not: c.children.length === 0 ? null : conditionJsonValue(c.children[0]) };
  }
  return c.leaf ? leafJsonValue(c.leaf) : {};
}

/** The leaf as a generic JSON value. */
export function leafJsonValue(l: Leaf): JsonValue {
  const out: JsonValue = { attr: l.attr, op: l.op };
  if (l.value !== null) out.value = l.value;
  if (l.values !== null) out.values = [...l.values];
  if (l.min) out.min = moneySpecJsonValue(l.min);
  if (l.max) out.max = moneySpecJsonValue(l.max);
  if (l.days !== null) out.days = [...l.days];
  if (l.from !== null) out.from = l.from;
  if (l.to !== null) out.to = l.to;
  if (l.tz !== null) out.tz = l.tz;
  return out;
}

/** The amount as a generic JSON value. */
export function moneySpecJsonValue(m: MoneySpec): JsonValue {
  return { minor: m.minor, currency: m.currency };
}

/** The action as a generic JSON value. */
export function actionJsonValue(a: Action): JsonValue {
  const out: JsonValue = {};
  if (a.gateways.length > 0) out.gateways = entriesJsonValue(a.gateways);
  if (a.fallback !== null) out.fallback = a.fallback;
  if (a.picker !== null) out.picker = a.picker;
  if (a.currency !== null) out.currency = a.currency;
  if (a.deny.length > 0) out.deny = [...a.deny];
  if (a.allow_only.length > 0) out.allow_only = [...a.allow_only];
  if (a.deny_methods.length > 0) out.deny_methods = [...a.deny_methods];
  if (a.tags.length > 0) out.tags = [...a.tags];
  if (a.methods !== null) out.methods = [...a.methods];
  if (a.surcharge !== null) out.surcharge = a.surcharge.map(surchargeJsonValue);
  if (a.country_sensitive) out.country_sensitive = true;
  if (a.markup_bps !== null) out.markup_bps = a.markup_bps;
  return out;
}

/** Route entries as generic JSON values. */
export function entriesJsonValue(entries: readonly RouteEntry[]): JsonValue[] {
  return entries.map(routeEntryJsonValue);
}

/** The route entry as a generic JSON value. */
export function routeEntryJsonValue(e: RouteEntry): JsonValue {
  const out: JsonValue = { gateway: e.gateway };
  if (e.methods !== null) out.methods = [...e.methods];
  if (e.currency !== null) out.currency = e.currency;
  if (e.currency_fallback !== null) out.currency_fallback = e.currency_fallback;
  if (e.label !== null) out.label = e.label;
  return out;
}

/** The surcharge as a generic JSON value. */
export function surchargeJsonValue(s: SurchargeSpec): JsonValue {
  const out: JsonValue = {};
  for (const key of ['name', 'bps', 'gateway', 'method', 'currency'] as const) {
    if (s[key] !== null) out[key] = s[key];
  }
  for (const key of ['fixed', 'min', 'max'] as const) {
    const v = s[key];
    if (v) out[key] = moneySpecJsonValue(v);
  }
  return out;
}

/** The default route as a generic JSON value. */
export function defaultRouteJsonValue(d: DefaultRoute): JsonValue {
  const out: JsonValue = { use: d.use };
  if (d.gateways.length > 0) out.gateways = entriesJsonValue(d.gateways);
  if (d.picker !== null) out.picker = d.picker;
  return out;
}

// ---- canonical JSON ---------------------------------------------------------------------------

/**
 * The canonical JSON text of a generic value: object keys sorted by their UTF-8 bytes, no
 * white space, numbers written as strings.
 */
export function canonical(value: unknown): string {
  const out: string[] = [];
  writeCanonical(out, toValue(value));
  return out.join('');
}

function writeCanonical(out: string[], value: Json): void {
  if (value === null) {
    out.push('null');
  } else if (typeof value === 'boolean') {
    out.push(value ? 'true' : 'false');
  } else if (value instanceof JsonNumber) {
    writeString(out, value.text);
  } else if (typeof value === 'string') {
    writeString(out, value);
  } else if (Array.isArray(value)) {
    out.push('[');
    value.forEach((item, i) => {
      if (i > 0) out.push(',');
      writeCanonical(out, item);
    });
    out.push(']');
  } else {
    const keys = Object.keys(value);
    sortStrings(keys);
    out.push('{');
    keys.forEach((k, i) => {
      if (i > 0) out.push(',');
      writeString(out, k);
      out.push(':');
      writeCanonical(out, value[k]);
    });
    out.push('}');
  }
}

const HEX = '0123456789abcdef';

/** Escapes like serde_json: quote, backslash and control characters only. */
function writeString(out: string[], s: string): void {
  let b = '"';
  for (const ch of s) {
    const c = ch.charCodeAt(0);
    switch (ch) {
      case '"':
        b += '\\"';
        break;
      case '\\':
        b += '\\\\';
        break;
      case '\b':
        b += '\\b';
        break;
      case '\f':
        b += '\\f';
        break;
      case '\n':
        b += '\\n';
        break;
      case '\r':
        b += '\\r';
        break;
      case '\t':
        b += '\\t';
        break;
      default:
        b += c < 0x20 ? '\\u00' + HEX[c >> 4] + HEX[c & 0xf] : ch;
    }
  }
  out.push(b + '"');
}
