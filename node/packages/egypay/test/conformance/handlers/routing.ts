/** The routing operations: evaluate, refilter, merge, validate, resolve_country. */
import { decodeJson, encodeJson, isObject, type Json, type JsonObject } from '../../../src/index.js';
import {
  contextFromSpec,
  contextResolveCountry,
  gatewayFactsFromValue,
  merge,
  mergedRulesCanonicalJson,
  mergedRulesHash,
  planFor,
  planFromValue,
  planJson,
  refilter,
  reportErrorCodes,
  reportWarningCodes,
  ruleLayerFromValue,
  validate,
  validateJson,
  type Decision,
  type Diagnostic,
  type Report,
  type RuleLayer,
} from '../../../src/routing/index.js';
import { registerHandlers, str, type Case } from '../vectors.js';

/** input.layers, else input.rules as the one central config layer. */
function layers(input: JsonObject): RuleLayer[] {
  const raw: Json = 'layers' in input ? input.layers : [{ owner: 'central', source: 'config', rules: input.rules ?? null }];
  if (raw === null) return [];
  if (!Array.isArray(raw)) throw new Error('layers must be an array');
  return raw.map(ruleLayerFromValue);
}

function nowOf(input: JsonObject): Date {
  const text = str(input, 'now');
  const d = new Date(text);
  if (Number.isNaN(d.getTime())) throw new Error(`bad now \`${text}\``);
  return d;
}

/** A JSON value with its keys in a stable order, for multiset comparison. */
function normalized(value: unknown): string {
  return encodeJson(value);
}

function sameMultiset(a: unknown[], b: unknown[]): boolean {
  if (a.length !== b.length) return false;
  const ka = a.map(normalized).sort();
  const kb = b.map(normalized).sort();
  return ka.every((k, i) => k === kb[i]);
}

/**
 * The decision as the vectors record it. methods appear only for gateways whose expected
 * candidate has them; constraints, fallback_used, legacy and diagnostics only when the case pins
 * them; dropped compares as a multiset.
 */
function summary(decision: Decision, expected: JsonObject, diagnostics: string[] | null): JsonObject {
  const wantsMethods = new Set<string>();
  const expectedCandidates = Array.isArray(expected.candidates) ? expected.candidates : [];
  for (const c of expectedCandidates) {
    if (isObject(c) && 'methods' in c && typeof c.gateway === 'string') wantsMethods.add(c.gateway);
  }
  const candidates: Json[] = decision.candidates.map((c) => {
    const out: JsonObject = {
      gateway: c.gateway,
      role: c.role,
      currency: c.currency,
      amount: c.amount ? c.amount.minor.toString() : null,
    };
    if (wantsMethods.has(c.gateway)) out.methods = [...c.methods];
    return out;
  });
  let dropped: Json[] = decision.dropped.map((c) => ({ gateway: c.gateway, reason: c.reason }));
  const want = expected.dropped;
  if (Array.isArray(want) && sameMultiset(dropped, want)) dropped = want;
  const got: JsonObject = {
    route_rule: decision.route_rule,
    error: decision.error,
    candidates,
    dropped,
  };
  const optional: JsonObject = {
    constraints: [...decision.constraints],
    fallback_used: decision.fallback_used,
    legacy: decision.legacy,
    diagnostics: diagnostics,
  };
  for (const [key, value] of Object.entries(optional)) if (key in expected) got[key] = value;
  return got;
}

const codes = (list: Diagnostic[]) => list.map((d) => d.code);
const expectedOf = (c: Case): JsonObject => (isObject(c.expected) ? c.expected : {});

registerHandlers({
  'routing.evaluate': (_ctx, c) => {
    const input = c.input;
    const [merged, diagnostics] = merge(layers(input));
    const rc = contextFromSpec(input.context);
    const now = nowOf(input);
    const facts = gatewayFactsFromValue(input.facts ?? null);
    const plan = planFor(merged, rc, now);
    return summary(refilter(plan, rc, facts), expectedOf(c), codes(diagnostics));
  },
  'routing.refilter': (_ctx, c) => {
    const input = c.input;
    const [merged] = merge(layers(input));
    const rc = contextFromSpec(input.context);
    const now = nowOf(input);
    const snapshot = planFor(merged, rc, now);
    // The snapshot is stored as JSON and read back.
    const stored = planFromValue(decodeJson(encodeJson(planJson(snapshot))));
    const expected = expectedOf(c);
    const out: JsonObject = {};
    for (const [from, to] of [
      ['facts_at_snapshot', 'at_snapshot'],
      ['facts', 'after'],
    ]) {
      const facts = gatewayFactsFromValue(input[from] ?? null);
      const want = isObject(expected[to]) ? (expected[to] as JsonObject) : {};
      out[to] = summary(refilter(stored, rc, facts), want, null);
    }
    return out;
  },
  'routing.merge': (_ctx, c) => {
    const [merged, diagnostics] = merge(layers(c.input));
    const expected = expectedOf(c);
    const out: JsonObject = {};
    if ('order' in expected) out.order = merged.rules.map((r) => r.rule.id);
    if (isObject(expected.gateways)) {
      const gateways: JsonObject = {};
      for (const id of Object.keys(expected.gateways)) {
        const found = merged.rules.find((r) => r.rule.id === id);
        gateways[id] = found ? found.rule.then.gateways.map((g) => g.gateway) : [];
      }
      out.gateways = gateways;
    }
    if ('diagnostics' in expected) out.diagnostics = codes(diagnostics);
    if ('canonical' in expected) out.canonical = mergedRulesCanonicalJson(merged);
    if ('rules_hash' in expected) out.rules_hash = mergedRulesHash(merged);
    return out;
  },
  'routing.validate': (_ctx, c) => {
    const input = c.input;
    const facts = gatewayFactsFromValue(input.facts ?? null);
    const fxAvailable = input.fx_available === true;
    let report: Report;
    if ('document' in input) {
      report = validateJson(input.document, facts, fxAvailable);
    } else {
      const [merged, diagnostics] = merge(layers(input));
      report = validate(merged, facts, fxAvailable);
      report.warnings.push(...diagnostics);
    }
    return { errors: reportErrorCodes(report), warnings: reportWarningCodes(report) };
  },
  'routing.resolve_country': (_ctx, c) => {
    const input = c.input;
    const spec: JsonObject = {
      amount: { minor: '100', currency: 'EGP' },
      country_signals: input.signals ?? null,
    };
    if ('precedence' in input) spec.country_precedence = input.precedence;
    const resolution = contextResolveCountry(contextFromSpec(spec));
    return { value: resolution.value, source: resolution.source, ip_anonymous: resolution.ip_anonymous };
  },
});
