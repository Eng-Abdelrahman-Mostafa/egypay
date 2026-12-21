/**
 * Rule validation: the error and warning codes shared with the other ports.
 *
 *   errors:   schema, duplicate_id, unknown_attribute, unknown_operator, bad_operand,
 *             post_hoc_attribute, invalid_country, invalid_currency, invalid_timezone, range_empty,
 *             unknown_gateway, currency_unsupported, method_unsupported, fx_unavailable,
 *             fixed_fee_without_currency, empty_route
 *   warnings: gateway_not_configured, unreachable_rule, conflicting_currency,
 *             locked_override_ignored, not_operator_on_missing, no_catch_all
 */
import { EgypayError } from '../gateway/errors.js';
import { isObject } from '../gateway/json.js';
import { asciiEqualFold, asciiLower, asciiUpper, hasKey, sortedSet } from './ascii.js';
import { PostHocAttributes, isAttribute, isCountryAttribute, normalizeCountry } from './context.js';
import { gatewayFactTakes, isTimeZone, weekdayNames, type GatewayFact, type GatewayFacts } from './evaluate.js';
import { newDiagnostic, single, type Diagnostic, type MergedRules } from './merge.js';
import {
  CondAll,
  CondAny,
  CondLeaf,
  CondNot,
  CurrencyBase,
  CurrencyLocal,
  KindConstrain,
  KindRoute,
  OpAny,
  OpBetween,
  OpContainsAll,
  OpDisjoint,
  OpEq,
  OpExists,
  OpIntersects,
  OpMissing,
  OpNe,
  OpTime,
  UseNone,
  actionMarkup,
  currencyChoiceCode,
  isOp,
  moneySpecMinorUnits,
  ruleCheckShape,
  type Condition,
  type CurrencyChoice,
  type Leaf,
  type RouteEntry,
  type Rule,
} from './rules.js';
import { decodeRuleSet, isAlpha3 } from './rules_json.js';

/** Validation results. */
export interface Report {
  /** Problems that make the rules unusable. */
  errors: Diagnostic[];
  /** Things that are probably not what was meant. */
  warnings: Diagnostic[];
}

/** No errors. */
export function reportIsOk(r: Report): boolean {
  return r.errors.length === 0;
}

/** The error codes, sorted and unique. */
export function reportErrorCodes(r: Report): string[] {
  return sortedSet(r.errors.map((d) => d.code));
}

/** The warning codes, sorted and unique. */
export function reportWarningCodes(r: Report): string[] {
  return sortedSet(r.warnings.map((d) => d.code));
}

const addError = (r: Report, code: string, rule: string, message: string) => r.errors.push(newDiagnostic(code, rule, message));
const addWarning = (r: Report, code: string, rule: string, message: string) =>
  r.warnings.push(newDiagnostic(code, rule, message));

/**
 * Validates a rule-set document as a generic JSON value (what an admin form or a config file
 * holds): the shape first, then everything validate checks.
 */
export function validateJson(value: unknown, facts: GatewayFacts, fxAvailable: boolean): Report {
  const report: Report = { errors: [], warnings: [] };
  // Codes a typed parse would fold into schema.
  if (isObject(value)) {
    const rules = hasKey(value, 'rules') ? value.rules : undefined;
    if (Array.isArray(rules)) {
      const ids = new Set<string>();
      for (const rule of rules) {
        const m = isObject(rule) ? rule : {};
        const id = hasKey(m, 'id') && typeof m.id === 'string' ? m.id : '';
        if (id !== '') {
          if (ids.has(id)) addError(report, 'duplicate_id', id, `rule id \`${id}\` appears twice`);
          ids.add(id);
        }
        if (hasKey(m, 'when')) scanOperators(m.when, id, report);
      }
    }
  }
  if (report.errors.length > 0) return report;
  let set;
  try {
    set = decodeRuleSet(value);
  } catch (error) {
    addError(report, 'schema', '', `invalid routing rules: ${(error as Error).message}`);
    return report;
  }
  if (set.version !== '1') {
    addError(report, 'schema', '', `version \`${set.version}\` is not supported (expected "1")`);
    return report;
  }
  const rest = validate(single(set), facts, fxAvailable);
  report.errors.push(...rest.errors);
  report.warnings.push(...rest.warnings);
  return report;
}

function scanOperators(condition: unknown, rule: string, report: Report): void {
  if (!isObject(condition)) return;
  const m = condition;
  for (const key of ['all', 'any']) {
    const children = hasKey(m, key) ? m[key] : undefined;
    if (Array.isArray(children)) for (const child of children) scanOperators(child, rule, report);
  }
  if (hasKey(m, 'not')) scanOperators(m.not, rule, report);
  const op = hasKey(m, 'op') ? m.op : undefined;
  if (typeof op === 'string' && !isOp(op)) addError(report, 'unknown_operator', rule, `unknown operator \`${op}\``);
}

/** Validates merged rules against the owner's gateways. fxAvailable: a rate source is registered. */
export function validate(rules: MergedRules, facts: GatewayFacts, fxAvailable: boolean): Report {
  const report: Report = { errors: [], warnings: [] };
  let routeCatchAll = '';
  const forcedCurrencies: { currency: string; rule: string }[] = [];
  let hasCatchAll = false;
  for (const merged of rules.rules) {
    const rule = merged.rule;
    try {
      ruleCheckShape(rule);
    } catch (error) {
      if (!(error instanceof EgypayError)) throw error;
      const code = rule.kind === KindRoute && rule.then.gateways.length === 0 ? 'empty_route' : 'bad_operand';
      addError(report, code, rule.id, error.message);
    }
    if (rule.when) checkCondition(rule.when, rule, report);
    checkAction(rule, facts, fxAvailable, report);
    if (!rule.enabled) continue;
    if (rule.kind === KindRoute) {
      if (routeCatchAll !== '') {
        addWarning(
          report,
          'unreachable_rule',
          rule.id,
          `route rule \`${rule.id}\` never runs: \`${routeCatchAll}\` matches everything before it`,
        );
      }
      if (isCatchAll(rule.when)) {
        hasCatchAll = true;
        if (routeCatchAll === '') routeCatchAll = rule.id;
      }
    } else if (rule.kind === KindConstrain) {
      if (rule.then.currency !== null) forcedCurrencies.push({ currency: rule.then.currency, rule: rule.id });
    }
  }
  if (new Set(forcedCurrencies.map((f) => f.currency)).size > 1) {
    for (const f of forcedCurrencies) {
      addWarning(report, 'conflicting_currency', f.rule, 'constraints force different currencies; the first matching one wins');
    }
  }
  if (rules.default.use === UseNone && !hasCatchAll) {
    addWarning(
      report,
      'no_catch_all',
      '',
      'the default is `none` and no route rule matches everything: some checkouts get no gateway',
    );
  }
  for (const entry of rules.default.gateways) checkEntry('default', entry, null, facts, fxAvailable, report);
  return report;
}

function isCatchAll(when: Condition | null): boolean {
  if (when === null) return true;
  switch (when.kind) {
    case CondLeaf:
      return when.leaf !== null && when.leaf.op === OpAny;
    case CondAll:
      return when.children.every((c) => isCatchAll(c));
  }
  return false;
}

/** Attributes that always have a value. */
function alwaysPresent(attribute: string): boolean {
  return attribute === 'currency' || attribute === 'amount' || attribute === 'now' || attribute === 'ip.anonymous';
}

function checkCondition(condition: Condition, rule: Rule, report: Report): void {
  switch (condition.kind) {
    case CondAll:
    case CondAny:
      for (const child of condition.children) checkCondition(child, rule, report);
      break;
    case CondNot: {
      if (condition.children.length === 0) return;
      const child = condition.children[0];
      if (child.kind === CondLeaf && child.leaf && !alwaysPresent(child.leaf.attr)) {
        const op = child.leaf.op;
        if (op !== OpExists && op !== OpMissing && op !== OpAny) {
          addWarning(
            report,
            'not_operator_on_missing',
            rule.id,
            `\`not\` around \`${op}\` is also true when \`${child.leaf.attr}\` is missing; \`not_in\`/\`ne\` are false then`,
          );
        }
      }
      checkCondition(child, rule, report);
      break;
    }
    case CondLeaf:
      if (condition.leaf) checkLeaf(condition.leaf, rule, report);
      break;
  }
}

/** Go's strconv.ParseUint(text, 10, 8) after an optional '+'. */
function parseU8(text: string): number | undefined {
  const t = text.startsWith('+') ? text.slice(1) : text;
  if (!/^[0-9]+$/.test(t)) return undefined;
  const v = Number(t);
  return v > 255 ? undefined : v;
}

function isHHMM(text: string | null): boolean {
  if (text === null) return true;
  const t = text;
  if (t.length !== 5 || t[2] !== ':') return false;
  const h = parseU8(t.slice(0, 2));
  const m = parseU8(t.slice(3));
  return h !== undefined && m !== undefined && h <= 24 && m < 60 && (t.slice(0, 2) !== '24' || t.slice(3) === '00');
}

function checkLeaf(leaf: Leaf, rule: Rule, report: Report): void {
  const id = rule.id;
  if (PostHocAttributes.includes(leaf.attr)) {
    addError(report, 'post_hoc_attribute', id, `\`${leaf.attr}\` is known only after the payment; it can't route`);
    return;
  }
  if (!isAttribute(leaf.attr)) {
    addError(report, 'unknown_attribute', id, `unknown attribute \`${leaf.attr}\``);
    return;
  }
  const setAttribute = leaf.attr === 'customer.groups' || leaf.attr === 'methods';
  const bad = (what: string) => addError(report, 'bad_operand', id, what);
  switch (leaf.op) {
    case OpEq:
    case OpNe:
      if (setAttribute) bad(`\`${leaf.attr}\` is a set: use intersects / contains_all`);
      break;
    case OpIntersects:
    case OpDisjoint:
    case OpContainsAll:
      if (!setAttribute) bad(`\`${leaf.op}\` on \`${leaf.attr}\` (not a set)`);
      break;
    case OpBetween:
      if (leaf.attr !== 'amount') bad('`between` applies only to `amount`');
      break;
    case OpTime: {
      if (leaf.tz !== null && !isTimeZone(leaf.tz)) addError(report, 'invalid_timezone', id, `unknown time zone \`${leaf.tz}\``);
      const daysOK = (leaf.days ?? []).every((day) => weekdayNames.includes(day));
      if (!daysOK || !isHHMM(leaf.from) || !isHHMM(leaf.to)) bad('`time` needs days mon…sun and HH:MM bounds');
      break;
    }
  }
  const operands = [...(leaf.values ?? [])];
  if (typeof leaf.value === 'string') operands.push(leaf.value);
  if (isCountryAttribute(leaf.attr)) {
    for (const value of operands) {
      if (normalizeCountry(value) === undefined) {
        addError(report, 'invalid_country', id, `\`${value}\` is not an ISO 3166-1 alpha-2 code`);
      }
    }
  }
  if (leaf.attr === 'currency') {
    for (const value of operands) {
      if (!isCurrency(value)) addError(report, 'invalid_currency', id, `\`${value}\` is not an ISO 4217 code`);
    }
  }
  if (leaf.op === OpBetween) {
    const currencies = new Set<string>();
    const bounds: bigint[] = [];
    for (const bound of [leaf.min, leaf.max]) {
      if (!bound) continue;
      if (!isCurrency(bound.currency)) addError(report, 'invalid_currency', id, `\`${bound.currency}\` is not an ISO 4217 code`);
      currencies.add(asciiUpper(bound.currency.trim()));
      const minor = moneySpecMinorUnits(bound);
      if (minor !== undefined) bounds.push(minor);
      else bad(`\`${bound.minor}\` is not minor units`);
    }
    const empty = currencies.size > 1 || (leaf.min !== null && leaf.max !== null && bounds.length === 2 && bounds[0] >= bounds[1]);
    if (empty) addError(report, 'range_empty', id, '`between` with min ≥ max, or bounds in different currencies');
  }
}

const isCurrency = (code: string) => isAlpha3(code.trim());

function checkAction(rule: Rule, facts: GatewayFacts, fxAvailable: boolean, report: Report): void {
  const then = rule.then;
  for (const name of [...then.deny, ...then.allow_only]) {
    if (!hasKey(facts.gateways, name)) addError(report, 'unknown_gateway', rule.id, `unknown gateway \`${name}\``);
  }
  if (then.currency !== null) checkChoice(rule.id, then.currency, null, fxAvailable, report);
  for (const entry of then.gateways) checkEntry(rule.id, entry, then.currency, facts, fxAvailable, report);
  if (then.markup_bps !== null && actionMarkup(then) === undefined) {
    addError(report, 'bad_operand', rule.id, '`markup_bps` must be a non-negative integer string');
  }
  for (const surcharge of then.surcharge ?? []) {
    if (surcharge.fixed && !isCurrency(surcharge.fixed.currency)) {
      addError(report, 'fixed_fee_without_currency', rule.id, 'a fixed surcharge must name its currency');
    }
  }
}

function checkChoice(rule: string, choice: CurrencyChoice, fact: GatewayFact | null, fxAvailable: boolean, report: Report): void {
  if (choice === CurrencyBase) return;
  if (choice === CurrencyLocal) {
    if (!fxAvailable) addError(report, 'fx_unavailable', rule, '`currency: local` converts, but no exchange-rate source is registered');
    return;
  }
  const code = choice;
  if (!isCurrency(code)) {
    addError(report, 'invalid_currency', rule, `\`${code}\` is not an ISO 4217 code`);
    return;
  }
  if (!fxAvailable) {
    addError(report, 'fx_unavailable', rule, `presenting in ${code} converts, but no exchange-rate source is registered`);
  }
  if (fact && !gatewayFactTakes(fact, code)) addError(report, 'currency_unsupported', rule, `the gateway doesn't take ${code}`);
}

function checkEntry(
  rule: string,
  entry: RouteEntry,
  routeCurrency: CurrencyChoice | null,
  facts: GatewayFacts,
  fxAvailable: boolean,
  report: Report,
): void {
  if (!hasKey(facts.gateways, entry.gateway)) {
    addError(report, 'unknown_gateway', rule, `unknown gateway \`${entry.gateway}\``);
    return;
  }
  const fact = facts.gateways[entry.gateway];
  if (!fact.configured) {
    addWarning(report, 'gateway_not_configured', rule, `\`${entry.gateway}\` has no credentials for this owner`);
  }
  const choice = entry.currency ?? routeCurrency;
  if (choice !== null) {
    if (entry.currency !== null) {
      checkChoice(rule, entry.currency, fact, fxAvailable, report);
    } else {
      const code = currencyChoiceCode(choice);
      if (code !== undefined && !gatewayFactTakes(fact, code)) {
        addError(report, 'currency_unsupported', rule, `\`${entry.gateway}\` doesn't take ${code}`);
      }
    }
  }
  if (entry.currency_fallback !== null) {
    checkChoice(rule, asciiUpper(entry.currency_fallback), fact, fxAvailable, report);
  }
  const fixed = choice !== null ? (currencyChoiceCode(choice) ?? '') : '';
  for (const raw of entry.methods ?? []) {
    const method = asciiLower(raw);
    const offered = fact.methods.length === 0 || fact.methods.some((m) => asciiEqualFold(m, method));
    if (!offered) {
      addError(report, 'method_unsupported', rule, `\`${entry.gateway}\` doesn't offer \`${method}\``);
      continue;
    }
    if (hasKey(fact.method_currencies, method) && fixed !== '') {
      const found = fact.method_currencies[method].some((c) => asciiEqualFold(c, fixed));
      if (!found) {
        addError(report, 'method_unsupported', rule, `\`${method}\` on \`${entry.gateway}\` isn't available in ${fixed}`);
      }
    }
  }
}
