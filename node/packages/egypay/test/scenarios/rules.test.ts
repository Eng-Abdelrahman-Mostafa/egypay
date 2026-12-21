/** Port of go/scenarios_rules_test.go (routing rules: S-RULE-001..012). */
import knexFactory from 'knex';
import { describe, expect, it } from 'vitest';
import { type Config, configDriver, fromEnv, mapEnv } from '../../src/config.js';
import { type FakeGateway, paidWebhook, testSecret } from '../../src/drivers/fake.js';
import { type CheckoutRequest, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { EgypayError } from '../../src/gateway/errors.js';
import { newRefundRequest } from '../../src/gateway/gateway.js';
import { type Money, egp } from '../../src/gateway/money.js';
import { parseStaticRates } from '../../src/fx/index.js';
import { type GatewayOption, newSelection } from '../../src/intents.js';
import { toBigInt } from '../../src/db/database.js';
import { Package } from '../../src/package.js';
import { newStaticRules } from '../../src/rules-sources.js';
import { type AdminRequest, adminHeader } from '../../src/routing-state.js';
import { decisionCandidate, decisionTrace } from '../../src/routing/evaluate.js';
import { newContext, withCountry, withGroup } from '../../src/routing/context.js';
import type { RuleSet } from '../../src/routing/rules.js';
import { parseRuleSet } from '../../src/routing/rules_json.js';
import { reportIsOk } from '../../src/routing/validate.js';
import { credentialsFunc, tenantScope } from '../../src/scope.js';
import { Quotes, RoutingRules } from '../../src/store/intents.js';
import * as store from '../../src/store/store.js';
import { engines, env, type Harness, rejection } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus, find, mergeEnv, usd } from './helpers.js';

/** twoRules: `fake` takes Egyptian customers in EGP; `intl` (a fake that only takes USD) everyone else. */
const twoRules = `{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}`;

function rulesEnv(extra: Record<string, string>): Record<string, string> {
  return mergeEnv(
    mergeEnv(env(), {
      EGYPAY_DRIVERS: 'intl',
      EGYPAY_INTL_DRIVER: 'fake',
      EGYPAY_INTL_SECRET: testSecret,
      EGYPAY_INTL_CURRENCIES: 'USD',
      EGYPAY_FX_RATES: 'USD:EGP=48.25',
    }),
    extra,
  );
}

function rulesArea(extra: Record<string, string> | null): () => Config {
  return () => fromEnv(mapEnv(rulesEnv(extra ?? {})));
}

const withTwoRules = rulesArea({ EGYPAY_ROUTING_RULES: twoRules });

function egpOrder(minor: number): CheckoutRequest {
  return newCheckoutRequest(egp(minor));
}

function keyed(request: CheckoutRequest, key: string): CheckoutRequest {
  request.idempotency_key = key;
  return request;
}

function countryOrder(minor: number, country: string): CheckoutRequest {
  const request = egpOrder(minor);
  if (country !== '') request.customer = { ...request.customer, country };
  return request;
}

function checkouts(g: FakeGateway, want: number, what: string): void {
  expect(g.checkouts().length, `${what}: checkout calls`).toBe(want);
}

function rulesFakes(h: Harness): [FakeGateway, FakeGateway] {
  h.fake = h.egypay.fake('fake');
  return [h.fake, h.egypay.fake('intl')];
}

function optionOf(options: GatewayOption[], gatewayName: string): GatewayOption | null {
  return options.find((o) => o.gateway === gatewayName) ?? null;
}

function sameMoney(got: Money | null | undefined, want: Money): boolean {
  return got !== null && got !== undefined && got.minor === want.minor && got.currency === want.currency;
}

function mustRules(text: string): RuleSet {
  return parseRuleSet(text);
}

/** A request to the routing admin routes, with the x-admin header when admin. */
function adminRequest(h: Harness, method: string, path: string, body: string, admin: boolean) {
  const headers: Record<string, string> = { 'content-type': 'application/json' };
  if (admin) headers['x-admin'] = 'yes';
  return h.egypay.serve({ method, url: path, headers, body }, h.context);
}

function decodeBody(response: { body: string }): Record<string, unknown> {
  return JSON.parse(response.body) as Record<string, unknown>;
}

describe('routing rules scenarios', () => {
  it('S-RULE-001 an Egyptian customer pays locally', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-001');
    await engines(withTwoRules, async (h) => {
      const [local, intl] = rulesFakes(h);
      const started = await h.payments().checkoutRouted(countryOrder(100000, 'EG'), null, h.context);
      const p = started.payment;
      expect(p.provider).toBe('fake');
      expect(sameMoney(p.amount, egp(100000))).toBe(true);
      expect(p.baseAmount).toBeNull();
      expect(p.routingRule).toBe('egypt');
      expect(started.intent?.country).toBe('EG');
      expect(started.intent?.rulesHash).not.toBeNull();
      checkouts(local, 1, 'fake');
      checkouts(intl, 0, 'intl');
    });
  });

  it('S-RULE-002 a foreign customer pays in USD', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-002');
    await engines(withTwoRules, async (h) => {
      const [local] = rulesFakes(h);
      const payments = h.payments();
      const p = (await payments.checkoutRouted(countryOrder(100000, 'de'), null, h.context)).payment;
      // 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
      expect(p.provider).toBe('intl');
      expect(sameMoney(p.amount, usd(2073))).toBe(true);
      expect(sameMoney(p.baseAmount, egp(100000))).toBe(true);
      expect(p.fxQuoteId).not.toBeNull();
      expect(p.routingRule).toBe('world');
      checkouts(local, 0, 'fake');
      expectStatus((await h.post('/egypay/webhooks/intl', paidWebhook(p.reference, p.amount))).status, 200, 'paid webhook');
      expect((await find(h, p.reference)).status).toBe('paid');

      // Another foreign order, answered with the intent's EGP amount: a mismatch.
      const other = (await payments.checkoutRouted(countryOrder(50000, 'FR'), null, h.context)).payment;
      await h.post('/egypay/webhooks/intl', paidWebhook(other.reference, egp(50000)));
      expect((await find(h, other.reference)).status, 'a webhook in the wrong currency settled the payment').not.toBe('paid');
    });
  });

  it('S-RULE-003 the rate stays locked on the intent', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-003');
    await engines(withTwoRules, async (h) => {
      rulesFakes(h);
      const payments = h.payments();
      const intent = await payments.createIntent(keyed(countryOrder(100000, 'US'), 'order-7'), h.context);
      const first = optionOf(await payments.options(intent.reference, h.context), 'intl');
      expect(first).not.toBeNull();
      expect(first!.total.minor).toBe(2073n);
      expect(sameMoney(first!.base_amount, egp(100000))).toBe(true);
      expect(first!.rate).toBeDefined();

      // The rate source moves; the intent keeps its quote.
      h.egypay.setRates(parseStaticRates('USD:EGP=50'));
      const again = optionOf(await payments.options(intent.reference, h.context), 'intl');
      expect(again?.total.minor).toBe(2073n);
      const decision = await payments.decision(intent.reference, h.context);
      expect(decision).not.toBeNull();
      expect(decision!.route_rule).toBe('world');
      expect(decisionCandidate(decision!, 'intl')).not.toBeNull();
      expect(decisionCandidate(decision!, 'intl')!.quote).not.toBeNull();

      // A fresh intent gets the new rate.
      const other = await payments.createIntent(countryOrder(100000, 'US'), h.context);
      const fresh = optionOf(await payments.options(other.reference, h.context), 'intl');
      expect(fresh?.total.minor).toBe(2000n);
    });
  });

  it('S-RULE-004 an unknown country takes the default route', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-004');
    await engines(withTwoRules, async (h) => {
      const [local, intl] = rulesFakes(h);
      const payments = h.payments();
      const started = await payments.checkoutRouted(countryOrder(100000, ''), null, h.context);
      expect(started.payment.provider).toBe('fake');
      expect(started.payment.routingRule).toBeNull();
      checkouts(local, 1, 'fake');
      checkouts(intl, 0, 'intl');
      const decision = await payments.decision(started.intent!.reference, h.context);
      expect(decision).not.toBeNull();
      expect(decision!.country.value).toBeNull();
      for (const step of decision!.steps) expect(step.matched, `matched step ${step.rule}`).toBe(false);
    });
  });

  it('S-RULE-005 execute refuses a gateway the decision does not offer', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-005');
    const rules = `{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }`;
    await engines(rulesArea({ EGYPAY_ROUTING_RULES: rules }), async (h) => {
      const [, intl] = rulesFakes(h);
      const payments = h.payments();
      const intent = await payments.createIntent(countryOrder(10000, 'EG'), h.context);
      const error = await rejection(payments.execute(intent.reference, newSelection('intl'), h.context));
      expect(error).toBeInstanceOf(EgypayError);
      expect((error as EgypayError).code).toBe('not_allowed');
      expect((error as EgypayError).webhookStatus()).toBe(403);
      checkouts(intl, 0, 'intl');
      const denied = optionOf(await payments.options(intent.reference, h.context), 'intl');
      expect(denied).not.toBeNull();
      expect(denied!.available).toBe(false);
      expect(denied!.reason).toBe('denied_by:no-intl-for-egypt');
      const started = await payments.execute(intent.reference, newSelection('fake'), h.context);
      expect(started.payment.provider).toBe('fake');
    });
  });

  it('S-RULE-006 a locked central rule beats the tenant\'s', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-006');
    await engines(rulesArea(null), async (h) => {
      const [local, intl] = rulesFakes(h);
      const central = mustRules(`{ "version": "1", "rules": [
            { "id": "sanctions", "kind": "constrain", "locked": true,
              "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
              "then": { "deny": ["intl"] } },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "fake" } ] } } ] }`);
      // The tenant replaces both: the unlocked route is theirs, the locked rule stays.
      const tenant = mustRules(`{ "version": "1", "rules": [
            { "id": "sanctions", "enabled": false },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }`);
      h.egypay.setRulesSources(newStaticRules().central(central).tenant('7', tenant));
      // The tenant's own merchant accounts.
      h.egypay.resolveCredentialsWith(credentialsFunc((_ctx, _owner, name, base) => configDriver(base, name).credential('secret', testSecret)));
      const payments = h.payments().scope(tenantScope('7'));

      const german = await payments.checkoutRouted(countryOrder(50000, 'DE'), null, h.context);
      expect(german.payment.provider).toBe('intl');
      expect(german.payment.amount.currency).toBe('USD');
      const american = await payments.checkoutRouted(countryOrder(50000, 'US'), null, h.context);
      expect(american.payment.provider).toBe('fake');
      const decision = await payments.decision(american.intent!.reference, h.context);
      expect(decision!.constraints).toEqual(['sanctions']);
      expect(decision!.dropped.some((c) => c.gateway === 'intl' && c.reason === 'denied_by:sanctions'), JSON.stringify(decision!.dropped)).toBe(true);
      checkouts(intl, 1, 'intl');
      checkouts(local, 1, 'fake');
      const report = await payments.validateRoutingRules(h.context);
      expect(
        report.warnings.some((d) => d.code === 'locked_override_ignored' && d.rule === 'sanctions'),
        JSON.stringify(report.warnings),
      ).toBe(true);
    });
  });

  it('S-RULE-007 an intent opened before any rule is decided when used', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-007');
    await engines(rulesArea(null), async (h) => {
      rulesFakes(h);
      const payments = h.payments();
      const intent = await payments.createIntent(countryOrder(100000, 'FR'), h.context);
      expect(intent.rulesHash, 'an intent without rules has a rules hash').toBeNull();
      expect(await payments.decision(intent.reference, h.context)).toBeNull();

      // Rules arrive; the open intent is decided the next time it is used.
      h.egypay.setRulesSources(newStaticRules().central(mustRules(twoRules)));
      const option = optionOf(await payments.options(intent.reference, h.context), 'intl');
      expect(option?.available).toBe(true);
      const stored = await payments.intent(intent.reference, h.context);
      expect(stored?.country).toBe('FR');
      expect(stored?.rulesHash).not.toBeNull();
      const started = await payments.execute(intent.reference, newSelection('intl'), h.context);
      expect(sameMoney(started.payment.amount, usd(2073))).toBe(true);
    });
  });

  it('S-RULE-008 simulate explains without storing', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-008');
    await engines(withTwoRules, async (h) => {
      rulesFakes(h);
      const quotes = await h.count(Quotes);
      const intents = await h.count(store.Intents);
      const decision = await h.payments().simulate(withCountry(newContext(egp(100000)), 'SA'), h.context);
      expect(decision.route_rule).toBe('world');
      const candidate = decisionCandidate(decision, 'intl');
      expect(candidate).not.toBeNull();
      expect(sameMoney(candidate!.amount, usd(2073))).toBe(true);
      expect(candidate!.quote).toBeNull();
      const route = decisionTrace(decision).route as Record<string, unknown>;
      expect(route.rule).toBe('world');
      expect(await h.count(Quotes), 'simulate stored a quote').toBe(quotes);
      expect(await h.count(store.Intents), 'simulate stored an intent').toBe(intents);
    });
  });

  it('S-RULE-009 unreadable configured rules fail closed', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-009');
    await engines(rulesArea({ EGYPAY_ROUTING_RULES: '{ not json' }), async (h) => {
      const [local, intl] = rulesFakes(h);
      await expectCode(h.payments().checkoutRouted(countryOrder(10000, 'EG'), null, h.context), 'config');
      checkouts(local, 0, 'fake');
      checkouts(intl, 0, 'intl');
    });
  });

  it('S-RULE-010 a base-currency refund takes the proportional share', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-010');
    await engines(withTwoRules, async (h) => {
      rulesFakes(h);
      const payments = h.payments();
      const p = (await payments.checkoutRouted(countryOrder(100000, 'GB'), null, h.context)).payment;
      expectStatus((await h.post('/egypay/webhooks/intl', paidWebhook(p.reference, p.amount))).status, 200, 'paid webhook');
      expect(sameMoney(p.amount, usd(2073))).toBe(true);
      // A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
      const first = await payments.refundInBase(p.reference, egp(33333), newRefundRequest(egp(0)), h.context);
      expect(first.amountMinor).toBe(691n);
      expect(first.currency).toBe('USD');
      expect(first.baseAmountMinor).toBe(33333n);
      const rest = await payments.refundInBase(p.reference, egp(66667), newRefundRequest(egp(0)), h.context);
      expect(rest.amountMinor).toBe(1382n);
      const rows = (await h.db.table(store.Refunds).orderBy('id')) as Array<Record<string, unknown>>;
      expect(rows.length).toBe(2);
      expect(toBigInt(rows[0]!.amount_minor) + toBigInt(rows[1]!.amount_minor)).toBe(2073n);
      expect(rows[0]!.base_amount_minor).not.toBeNull();
      expect(toBigInt(rows[0]!.base_amount_minor)).toBe(33333n);
    });
  });

  it('S-RULE-011 the routing commands', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-011');
    /** An application on an in-memory SQLite database, migrated (Go's newApp). */
    const newApp = async (extra: Record<string, string>) => {
      const knex = knexFactory({
        client: 'better-sqlite3',
        connection: { filename: ':memory:', options: { safeIntegers: true } },
        useNullAsDefault: true,
        pool: { min: 1, max: 1 },
      });
      const pkg = new Package({ env: mapEnv(rulesEnv(extra)), knex });
      await pkg.migrate();
      return { pkg, close: () => knex.destroy() };
    };
    const succeeds = async (pkg: Package, line: string, ...contains: string[]) => {
      const result = await pkg.command(line);
      expect(result.exitCode, result.output).toBe(0);
      for (const text of contains) expect(result.output).toContain(text);
    };

    let app = await newApp({ EGYPAY_ROUTING_RULES: twoRules });
    try {
      app.pkg.egypay.fake('fake');
      app.pkg.egypay.fake('intl');
      await succeeds(app.pkg, 'egypay:routing:simulate --amount 1000.00 --country DE', 'rule world', 'intl', '20.73 USD');
      await succeeds(app.pkg, 'egypay:routing:simulate --amount 1000.00 --country EG --json', '"route_rule": "egypt"');
      await succeeds(app.pkg, 'egypay:routing:validate', 'central: ok');
      await succeeds(app.pkg, 'egypay:routing:export', 'current-route', 'listed_then_configured');
    } finally {
      await app.close();
    }

    // A rule naming a gateway that doesn't exist fails validation.
    const broken = `{"version": "1", "rules": [{"id": "x", "kind": "route",
        "then": {"gateways": [{"gateway": "nowhere"}]}}]}`;
    app = await newApp({ EGYPAY_ROUTING_RULES: broken });
    try {
      app.pkg.egypay.fake('fake');
      const result = await app.pkg.command('egypay:routing:validate');
      expect(result.exitCode, result.output).not.toBe(0);
      expect(result.output).toContain('unknown_gateway');
    } finally {
      await app.close();
    }
  });

  it('S-RULE-012 the routing admin routes are opt-in and gated', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-012');
    const body = '{"amount": {"minor": "100000", "currency": "EGP"}, "country_signals": {"explicit": "DE"}}';
    await engines(withTwoRules, async (h) => {
      // Off by default.
      const off = await adminRequest(h, 'POST', '/egypay/routing/simulate', '{"amount": {"minor": "100000", "currency": "EGP"}}', true);
      expectStatus(off.status, 404, 'admin routes off');
    });
    const on = rulesArea({
      EGYPAY_ROUTING_RULES: twoRules,
      EGYPAY_ROUTING_ADMIN_ROUTES: 'true',
      EGYPAY_ROUTING_RULES_TABLE: 'true',
    });
    await engines(on, async (h) => {
      rulesFakes(h);
      // On, but no gate: refused.
      expectStatus((await adminRequest(h, 'POST', '/egypay/routing/simulate', body, true)).status, 403, 'no gate');

      h.egypay.setRoutingAdminGate((request: AdminRequest) => (adminHeader(request, 'x-admin') === 'yes' ? 'ops' : null));
      expectStatus((await adminRequest(h, 'POST', '/egypay/routing/simulate', body, false)).status, 403, 'without the header');
      let response = await adminRequest(h, 'POST', '/egypay/routing/simulate', body, true);
      expectStatus(response.status, 200, 'simulate');
      const decision = decodeBody(response);
      const candidates = decision.candidates as Array<Record<string, unknown>>;
      expect(decision.route_rule, response.body).toBe('world');
      expect(candidates[0]!.gateway, response.body).toBe('intl');

      response = await adminRequest(h, 'GET', '/egypay/routing/rules', '', true);
      expectStatus(response.status, 200, 'rules');
      expect((decodeBody(response).rules as unknown[]).length).toBe(2);

      // A rule with errors is refused and not stored.
      response = await adminRequest(h, 'PUT', '/egypay/routing/rules/promo', '{"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}', true);
      expectStatus(response.status, 422, 'a broken rule');
      const errs = decodeBody(response).errors as Array<Record<string, unknown>>;
      expect(errs.length, response.body).toBeGreaterThan(0);
      expect(errs[0]!.code).toBe('unknown_gateway');
      expect(await h.count(RoutingRules)).toBe(0);

      // A good one is stored, with the gate's actor, and routes from then on.
      const vip = `{"kind": "route", "priority": "10",
            "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
            "then": {"gateways": [{"gateway": "fake"}]}}`;
      response = await adminRequest(h, 'PUT', '/egypay/routing/rules/vip', vip, true);
      expectStatus(response.status, 200, `the vip rule: ${response.body}`);
      const actors = (await h.db.table(RoutingRules).where('rule_id', 'vip').select('updated_by')) as Array<{ updated_by: unknown }>;
      expect(actors.length).toBe(1);
      expect(actors[0]!.updated_by).toBe('ops');
      const chosen = await h.payments().simulate(withGroup(withCountry(newContext(egp(100000)), 'DE'), 'vip'), h.context);
      expect(chosen.route_rule).toBe('vip');
      expectStatus((await adminRequest(h, 'POST', '/egypay/routing/validate', '', true)).status, 200, 'validate');
    });
  });
});

describe('routing admin', () => {
  it('stores, replaces, lists, validates, exports and deletes rules', { timeout: TIMEOUT }, async () => {
    await engines(rulesArea({ EGYPAY_ROUTING_RULES_TABLE: 'true' }), async (h) => {
      rulesFakes(h);
      const payments = h.payments();
      const entry = parseRuleSet(`{"version": "1", "rules": [{"id": "vip", "kind": "route", "priority": "5",
          "then": {"gateways": [{"gateway": "fake"}]}}]}`).rules[0]!;
      expect(reportIsOk(await payments.putRoutingRule(entry, null, 'ops', h.context))).toBe(true);
      entry.rule!.priority = 7n;
      expect(reportIsOk(await payments.putRoutingRule(entry, null, null, h.context))).toBe(true);
      const rows = (await h.db.table(RoutingRules).select('priority', 'version', 'updated_by')) as Array<Record<string, unknown>>;
      expect(rows.length).toBe(1);
      expect(toBigInt(rows[0]!.priority)).toBe(7n);
      expect(toBigInt(rows[0]!.version)).toBe(2n);
      expect(rows[0]!.updated_by).toBeNull();
      const merged = await payments.routingRules(h.context);
      expect(merged.rules.map((r) => [r.rule.id, r.source, r.rule.priority])).toEqual([['vip', 'database', 7n]]);
      expect(reportIsOk(await payments.validateRoutingRules(h.context))).toBe(true);
      const exported = await payments.exportRoutingRules(h.context);
      expect(exported.rules[0]!.rule!.id).toBe('current-route');
      expect(exported.rules[0]!.rule!.then.gateways.map((g) => g.gateway)).toEqual(['fake']);
      expect(await payments.deleteRoutingRule('vip', h.context)).toBe(true);
      expect(await payments.deleteRoutingRule('vip', h.context)).toBe(false);
      expect((await payments.routingRules(h.context)).rules.length).toBe(0);
    });
  });
});
