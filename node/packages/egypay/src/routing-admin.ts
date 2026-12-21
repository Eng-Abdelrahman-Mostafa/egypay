/**
 * The routing admin: validating, storing and exporting a scope's routing rules, the opt-in admin
 * routes (/{prefix}/routing/simulate, validate, rules, rules/{id}) behind the admin gate, and the
 * routing commands (egypay:routing:simulate, egypay:routing:validate, egypay:routing:export).
 */
import { type Command, type Console, type FlagSpec, type Flags, inOwner as enterOwner, registerCommand, scopeFlags, scopeKeys, scopeLabel } from './commands.js';
import { type Ctx, background } from './gateway/ctx.js';
import { EgypayError, errInvalidRequest } from './gateway/errors.js';
import { JsonNumber, decodeJson, encodeJson, isObject, toValue } from './gateway/json.js';
import { type Money, moneyDecimal, moneyFromDecimal, parseCurrency } from './gateway/money.js';
import type { Rate } from './fx/index.js';
import type { Egypay } from './manager.js';
import type { Payments } from './payments.js';
import { gatewayFacts, ruleLayers } from './routed.js';
import { type HttpRequest, type HttpResponse, enter as enterTenant, jsonError, maxBody, registerRoutingAdmin, respondJson } from './routes.js';
import { adminActor, headerMap } from './routing-state.js';
import { DatabaseRules, ruleEntryFrom } from './rules-sources.js';
import { contextFromSpec, newContext, withChannel, withGroup, withMethods, withPurpose } from './routing/context.js';
import type { CountryResolution } from './routing/context.js';
import { type Candidate, type Decision, type TraceStep } from './routing/evaluate.js';
import { type Diagnostic, type MergedRules, merge } from './routing/merge.js';
import { PickerListedThenConfigured, type RuleEntry, type RuleSet, newRouteEntry, newRuleSetBuilder } from './routing/rules.js';
import { defaultRouteJsonValue, ruleEntryJsonValue, ruleJsonValue, ruleSetJsonValue } from './routing/rules_json.js';
import { type Report, reportIsOk, validate, validateJson } from './routing/validate.js';

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

// ---- the payment service's routing admin -------------------------------------------------------

/**
 * Validate the scope's merged routing rules against its live gateways; what merging the layers
 * ignored (a tenant rule naming a locked central rule) is added to the warnings.
 */
export async function validateRoutingRules(p: Payments, ctx: Ctx = background): Promise<Report> {
  const owner = p.owner(ctx);
  const layers = await ruleLayers(p, ctx, owner);
  const [rules, merging] = merge(layers);
  const facts = await gatewayFacts(p, ctx, owner);
  const report = validate(rules, facts, p.e.rates().isAvailable());
  report.warnings.push(...merging);
  return report;
}

/** Validate a rule set document against the scope's live gateways. */
export async function validateRuleSet(p: Payments, document: unknown, ctx: Ctx = background): Promise<Report> {
  const facts = await gatewayFacts(p, ctx, p.owner(ctx));
  return validateJson(document, facts, p.e.rates().isAvailable());
}

/**
 * Validate a rule and, when it has no errors, store it in the payment_routing_rules table for
 * the scope (at position, null: its place or last), recording who changed it. The report is
 * returned either way.
 */
export async function putRoutingRule(
  p: Payments,
  entry: RuleEntry,
  position: bigint | null = null,
  updatedBy: string | null = null,
  ctx: Ctx = background,
): Promise<Report> {
  const document = { version: '1', rules: [ruleEntryJsonValue(entry)] };
  const report = await validateRuleSet(p, toValue(document), ctx);
  if (!reportIsOk(report)) return report;
  const owner = p.owner(ctx);
  await new DatabaseRules().put(p.in(ctx, owner), owner, entry, position, updatedBy);
  return report;
}

/** Remove a stored rule of the scope; false when there was none. */
export function deleteRoutingRule(p: Payments, id: string, ctx: Ctx = background): Promise<boolean> {
  const owner = p.owner(ctx);
  return new DatabaseRules().delete(p.in(ctx, owner), owner, id);
}

/** The rule set that routes exactly as the current (0.2) route does. */
export async function exportRoutingRules(p: Payments, ctx: Ctx = background): Promise<RuleSet> {
  const facts = await gatewayFacts(p, ctx, p.owner(ctx));
  return newRuleSetBuilder()
    .route('current-route', (rule) => {
      for (const name of facts.settings_route) rule.gateway(newRouteEntry(name));
      rule.picker(PickerListedThenConfigured).description('The route before rules (exported)');
    })
    .build();
}

// ---- JSON (Go's encoding of the routing types) -------------------------------------------------

/** Plain objects with their keys sorted, recursively (Go marshals maps sorted). */
function sortedMaps(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(sortedMaps);
  if (isObject(value) && Object.getPrototypeOf(value) === Object.prototype) {
    const out: Record<string, unknown> = {};
    for (const key of Object.keys(value).sort()) out[key] = sortedMaps((value as Record<string, unknown>)[key]);
    return out;
  }
  return value;
}

function moneyJson(m: Money): Record<string, unknown> {
  return { minor: m.minor, currency: m.currency };
}

function rateJson(r: Rate): Record<string, unknown> {
  const out: Record<string, unknown> = { from: r.from, to: r.to, rate: r.rate, per: r.per };
  if (r.on !== undefined && r.on !== null) out.on = r.on;
  out.provider = r.provider;
  return out;
}

/** A diagnostic as Go writes it (rule omitted when none). */
export function diagnosticJson(d: Diagnostic): Record<string, unknown> {
  const out: Record<string, unknown> = { code: d.code };
  if (d.rule !== null) out.rule = d.rule;
  out.message = d.message;
  return out;
}

function candidateJson(c: Candidate): Record<string, unknown> {
  const out: Record<string, unknown> = { gateway: c.gateway, role: c.role, methods: c.methods, currency: c.currency };
  if (c.amount !== null) out.amount = moneyJson(c.amount);
  if (c.rate !== null) out.rate = rateJson(c.rate);
  if (c.quote !== null) out.quote = c.quote;
  if (c.label !== null) out.label = c.label;
  out.available = c.available;
  if (c.reason !== null) out.reason = c.reason;
  return out;
}

function countryJson(c: CountryResolution): Record<string, unknown> {
  return { value: c.value, source: c.source, signals: sortedMaps(c.signals), ip_anonymous: c.ip_anonymous };
}

function stepJson(s: TraceStep): Record<string, unknown> {
  const out: Record<string, unknown> = { rule: s.rule, kind: s.kind, matched: s.matched };
  if (s.skipped !== null) out.skipped = s.skipped;
  if (s.conditions.length > 0) {
    out.conditions = s.conditions.map((c) => {
      const condition: Record<string, unknown> = { attr: c.attr, op: c.op };
      if (c.actual !== null) condition.actual = sortedMaps(c.actual);
      condition.result = c.result;
      return condition;
    });
  }
  return out;
}

/** A decision as Go writes it (its fields in order, empty optional fields omitted). */
export function decisionJson(d: Decision): Record<string, unknown> {
  return {
    rules_hash: d.rules_hash,
    route_rule: d.route_rule,
    constraints: d.constraints,
    candidates: d.candidates.map(candidateJson),
    dropped: d.dropped.map(candidateJson),
    fallback_used: d.fallback_used,
    error: d.error,
    country_sensitive: d.country_sensitive,
    tags: d.tags,
    country: countryJson(d.country),
    context: sortedMaps(d.context),
    steps: d.steps.map(stepJson),
    legacy: d.legacy,
  };
}

/** Merged rules as Go writes them. */
export function mergedRulesJson(m: MergedRules): Record<string, unknown> {
  return {
    rules: m.rules.map((r) => ({
      rule: sortedMaps(ruleJsonValue(r.rule)),
      layer_rank: r.layer_rank,
      source_order: r.source_order,
      position: r.position,
      source: r.source,
    })),
    default: sortedMaps(defaultRouteJsonValue(m.default)),
  };
}

/** A validation report as the admin routes answer it: ok, errors and warnings. */
export function reportJson(report: Report): Record<string, unknown> {
  return { ok: reportIsOk(report), errors: report.errors.map(diagnosticJson), warnings: report.warnings.map(diagnosticJson) };
}

/** Go's json.Marshal text of value: struct order kept, <, > and & escaped. */
function marshal(value: unknown): string {
  return encodeJson(value, { sortKeys: false }).replace(/</g, '\\u003c').replace(/>/g, '\\u003e').replace(/&/g, '\\u0026');
}

/** Go's json.MarshalIndent(value, "", "  ") text. */
export function marshalIndent(value: unknown): string {
  const text = marshal(value);
  let out = '';
  let depth = 0;
  let inString = false;
  const newline = () => '\n' + '  '.repeat(depth);
  for (let i = 0; i < text.length; i++) {
    const c = text[i]!;
    if (inString) {
      out += c;
      if (c === '\\') out += text[++i]!;
      else if (c === '"') inString = false;
      continue;
    }
    switch (c) {
      case '"':
        inString = true;
        out += c;
        break;
      case '{':
      case '[': {
        const close = c === '{' ? '}' : ']';
        if (text[i + 1] === close) {
          out += c + close;
          i++;
          break;
        }
        depth++;
        out += c + newline();
        break;
      }
      case '}':
      case ']':
        depth--;
        out += newline() + c;
        break;
      case ',':
        out += c + newline();
        break;
      case ':':
        out += ': ';
        break;
      default:
        out += c;
    }
  }
  return out;
}

// ---- routing admin routes ----------------------------------------------------------------------

function adminError(error: unknown): HttpResponse {
  let status = 500;
  if (error instanceof EgypayError) {
    if (error.code === 'not_found') status = 404;
    else if (error.code === 'invalid_request' || error.code === 'config') status = 422;
  }
  const message = status !== 500 ? messageOf(error) : 'request failed';
  return respondJson(status, marshal({ error: message }));
}

function adminJson(status: number, value: unknown): HttpResponse {
  return respondJson(status, marshal(value));
}

function parseAdminBody(body: Buffer): unknown {
  try {
    return decodeJson(body);
  } catch (error) {
    throw errInvalidRequest(`the body is not JSON: ${messageOf(error)}`);
  }
}

/** A JSON number that is a whole int64 (Go's json.Number.Int64), else undefined. */
function int64Of(n: JsonNumber): bigint | undefined {
  if (!/^-?\d+$/.test(n.text)) return undefined;
  const v = BigInt(n.text);
  return v >= -(2n ** 63n) && v < 2n ** 63n ? v : undefined;
}

/**
 * Serve /{prefix}/routing/...: simulate, validate, rules (list) and rules/{id} (put). Off unless
 * EGYPAY_ROUTING_ADMIN_ROUTES; every request goes through the gate (none installed: 403).
 */
export async function serveRoutingAdmin(e: Egypay, r: HttpRequest, segments: string[], ctx: Ctx = background): Promise<HttpResponse> {
  if (!e.config().routing.adminRoutes || segments.length === 0) return jsonError(404, 'not found');
  const method = r.method.toUpperCase();
  const action = segments[0]!;
  let args = segments.slice(1);
  let name: string;
  let id = '';
  let allowed = 'POST';
  if (action === 'simulate' && args.length <= 1) {
    name = 'simulate';
  } else if (action === 'validate' && args.length <= 1) {
    name = 'validate';
  } else if (action === 'rules' && method === 'GET' && args.length <= 1) {
    name = 'rules.list';
    allowed = 'GET';
  } else if (action === 'rules' && method === 'PUT' && args.length >= 1 && args.length <= 2 && args[0] !== '') {
    name = 'rules.put';
    allowed = 'PUT';
    id = args[0]!;
    args = args.slice(1);
  } else {
    return jsonError(404, 'not found');
  }
  if (method !== allowed) return jsonError(405, 'method not allowed');
  const tenant = args.length === 1 ? args[0]! : '';
  const raw = r.body === undefined ? Buffer.alloc(0) : typeof r.body === 'string' ? Buffer.from(r.body, 'utf8') : Buffer.from(r.body);
  const body = raw.subarray(0, maxBody);
  let actor = adminActor(ctx) ?? '';
  let admitted = actor !== '';
  const gate = e.routingAdminGate();
  if (!admitted && gate !== null) {
    const result = await gate({ method, action: name, tenant, headers: headerMap(r.headers) }, ctx);
    if (result !== null) {
      actor = result;
      admitted = true;
    }
  }
  if (!admitted) return respondJson(403, '{"error":"forbidden"}');
  const entered = await enterTenant(e, ctx, tenant);
  if ('status' in entered) return entered;
  const [tctx, payments] = entered;
  try {
    switch (name) {
      case 'simulate': {
        const value = parseAdminBody(body);
        let routingContext;
        try {
          routingContext = contextFromSpec(value);
        } catch (error) {
          throw errInvalidRequest(messageOf(error));
        }
        return adminJson(200, decisionJson(await payments.simulate(routingContext, tctx)));
      }
      case 'validate': {
        const report =
          body.toString('utf8').trim() === ''
            ? await payments.validateRoutingRules(tctx)
            : await payments.validateRuleSet(parseAdminBody(body), tctx);
        return adminJson(reportIsOk(report) ? 200 : 422, reportJson(report));
      }
      case 'rules.list':
        return adminJson(200, mergedRulesJson(await payments.routingRules(tctx)));
      default: {
        const value = parseAdminBody(body);
        if (!isObject(value)) throw errInvalidRequest(`rule \`${id}\`: expected an object`);
        const document = { ...(value as Record<string, unknown>) };
        let position: bigint | null = null;
        if (Object.prototype.hasOwnProperty.call(document, 'position')) {
          const n = document.position;
          if (n instanceof JsonNumber) position = int64Of(n) ?? null;
          delete document.position;
        }
        document.id = id;
        let entry: RuleEntry;
        try {
          entry = ruleEntryFrom(document);
        } catch (error) {
          throw errInvalidRequest(`rule \`${id}\`: ${messageOf(error)}`);
        }
        const report = await payments.putRoutingRule(entry, position, actor, tctx);
        return adminJson(reportIsOk(report) ? 200 : 422, reportJson(report));
      }
    }
  } catch (error) {
    return adminError(error);
  }
}

// ---- routing commands --------------------------------------------------------------------------

/** egypay:routing:simulate shows which gateways the routing rules pick for a payment, and why. It writes nothing. */
export class SimulateRoutingCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:routing:simulate';
  }
  description() {
    return 'Show which gateways the routing rules pick for a payment, and why';
  }
  flags(): FlagSpec[] {
    return [
      { name: 'amount', kind: 'string' },
      { name: 'currency', kind: 'string', default: 'EGP' },
      { name: 'country', kind: 'string' },
      { name: 'billing-country', kind: 'string' },
      { name: 'ip-country', kind: 'string' },
      { name: 'group', kind: 'list' },
      { name: 'channel', kind: 'string' },
      { name: 'purpose', kind: 'string' },
      { name: 'method', kind: 'list' },
      { name: 'tenant', kind: 'string' },
      { name: 'json', kind: 'bool' },
    ];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const text = (name: string) => flags.get(name) as string;
    const currency = parseCurrency(text('currency').toUpperCase());
    const amount = moneyFromDecimal(text('amount'), currency);
    const routingContext = withMethods(newContext(amount), ...(flags.get('method') as string[]));
    const signals = { ...routingContext.country_signals };
    if (text('country') !== '') signals.explicit = text('country');
    if (text('billing-country') !== '') signals.billing = text('billing-country');
    if (text('ip-country') !== '') signals.ip = text('ip-country');
    routingContext.country_signals = signals;
    for (const group of flags.get('group') as string[]) withGroup(routingContext, group);
    if (text('channel') !== '') withChannel(routingContext, text('channel'));
    if (text('purpose') !== '') withPurpose(routingContext, text('purpose'));
    const tenant = text('tenant');
    const [octx, payments] = enterOwner(this.e, ctx, tenant);
    const decision = await payments.simulate(routingContext, octx);
    if (flags.get('json') === true) {
      out.line(marshalIndent(decisionJson(decision)));
      return decision.error !== null ? 1 : 0;
    }
    const rule = decision.route_rule ?? '(default route)';
    const hash = decision.rules_hash.length > 12 ? decision.rules_hash.slice(0, 12) : decision.rules_hash;
    const country = decision.country.value ?? 'unknown';
    out.line(`${scopeLabel(tenant)}: rule ${rule} (rules ${hash}), country ${country}`);
    const rows: string[][] = [];
    for (const candidate of decision.candidates) {
      const shown = candidate.amount !== null ? moneyDecimal(candidate.amount) + ' ' + candidate.amount.currency : '';
      rows.push([candidate.gateway, candidate.role, shown]);
    }
    out.table(['Gateway', 'Role', 'Amount'], rows);
    for (const dropped of decision.dropped) out.warn(`dropped ${dropped.gateway}: ${dropped.reason ?? ''}`);
    if (decision.error !== null) {
      out.error(decision.error);
      return 1;
    }
    return 0;
  }
}

/** egypay:routing:validate validates the routing rules against each scope's live gateways. */
export class ValidateRoutingCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:routing:validate';
  }
  description() {
    return "Validate the routing rules against each scope's live gateways";
  }
  flags(): FlagSpec[] {
    return [...scopeFlags];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const keys = await scopeKeys(this.e, ctx, flags);
    let failures = 0;
    for (const key of keys) {
      const [octx, payments] = enterOwner(this.e, ctx, key);
      let report: Report;
      try {
        report = await payments.validateRoutingRules(octx);
      } catch (error) {
        out.error(`${scopeLabel(key)}: ${messageOf(error)}`);
        failures++;
        continue;
      }
      const describe = (d: Diagnostic) => `${scopeLabel(key)}: ${d.code} ${d.rule ?? '-'}: ${d.message}`;
      for (const d of report.errors) out.error(describe(d));
      for (const d of report.warnings) out.warn(describe(d));
      if (reportIsOk(report)) out.line(`${scopeLabel(key)}: ok (${report.warnings.length} warnings)`);
      else failures++;
    }
    return failures > 0 ? 1 : 0;
  }
}

/** egypay:routing:export prints the rule set that routes exactly as the current (0.2) route does. */
export class ExportRoutingCommand implements Command {
  constructor(readonly e: Egypay) {}
  name() {
    return 'egypay:routing:export';
  }
  description() {
    return 'Print the rule set that routes exactly as the current route does';
  }
  flags(): FlagSpec[] {
    return [{ name: 'tenant', kind: 'string' }];
  }
  async run(ctx: Ctx, flags: Flags, out: Console): Promise<number> {
    const [octx, payments] = enterOwner(this.e, ctx, flags.get('tenant') as string);
    const rules = await payments.exportRoutingRules(octx);
    out.line(marshalIndent(sortedMaps(ruleSetJsonValue(rules))));
    return 0;
  }
}

registerRoutingAdmin(serveRoutingAdmin);
registerCommand((e) => new SimulateRoutingCommand(e));
registerCommand((e) => new ValidateRoutingCommand(e));
registerCommand((e) => new ExportRoutingCommand(e));
