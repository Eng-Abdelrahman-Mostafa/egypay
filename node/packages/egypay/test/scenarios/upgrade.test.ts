/** Port of go/scenarios_upgrade_test.go. */
import type { Knex } from 'knex';
import { describe, expect, it } from 'vitest';
import { paidWebhook } from '../../src/drivers/fake.js';
import { egp } from '../../src/gateway/money.js';
import { allMigrations, migrate, type Migration } from '../../src/migrations/index.js';
import { newSelection } from '../../src/intents.js';
import { parseRuleSet } from '../../src/routing/rules_json.js';
import { newStaticRules } from '../../src/rules-sources.js';
import { tenantScope } from '../../src/scope.js';
import * as store from '../../src/store/store.js';
import { newHarness } from '../../src/testing/egypaytest.js';
import { ENGINES, type Engine, freshDatabase, server } from '../../src/testing/testdb.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectStatus, find } from './helpers.js';

/**
 * The schema an earlier release shipped: the migrations named before cutoff. The migrations of
 * each release are kept unchanged by name, so a release's schema is a prefix of the current list.
 */
function migrationsBefore(cutoff: string): Migration[] {
  return allMigrations().filter((m) => m.name < cutoff);
}

/** Run fn on a fresh database of every configured engine, migrated as release cutoff left it. */
async function releaseDatabases(cutoff: string, fn: (knex: Knex, engine: Engine) => Promise<void>): Promise<void> {
  for (const engine of ENGINES) {
    if (server(engine) === undefined) continue;
    const database = await freshDatabase(engine);
    try {
      await migrate(database.knex, migrationsBefore(cutoff));
      await fn(database.knex, engine);
    } catch (error) {
      if (error instanceof Error) error.message = `[${engine}] ${error.message}`;
      throw error;
    } finally {
      await database.cleanup();
    }
  }
}

async function idOf(knex: Knex, table: string, reference: string): Promise<bigint> {
  const row = (await knex(table).select('id').where('reference', reference).first()) as { id: unknown };
  return BigInt(row.id as number | string | bigint);
}

/**
 * Store a 25000 EGP fake payment and its checkout event as an earlier release wrote them
 * (ownerColumn is tenant_key before 0.2, tenant_id since).
 */
async function insertOldPayment(knex: Knex, ownerColumn: string, tenant: string, reference: string, status: string): Promise<bigint> {
  const now = new Date();
  await knex(store.Transactions).insert({
    [ownerColumn]: tenant,
    provider: 'fake',
    driver: 'fake',
    reference,
    amount_minor: 25000,
    refunded_minor: 0,
    currency: 'EGP',
    status,
    metadata: '{}',
    created_at: now,
    updated_at: now,
  });
  const id = await idOf(knex, store.Transactions, reference);
  const event: Record<string, unknown> = { payment_transaction_id: id.toString(), to_status: 'pending', source: 'checkout', created_at: now };
  if (ownerColumn === 'tenant_id') event.tenant_id = tenant;
  await knex(store.Events).insert(event);
  return id;
}

/**
 * CheckoutRequest::new(100000 EGP) with customer country DE and an empty reference, serialized as
 * the reference implementation stores an intent's request template.
 */
const oldIntentRequest =
  '{"reference":"","amount":{"minor":100000,"currency":"EGP"},"description":null,' +
  '"customer":{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"},' +
  '"items":[],"methods":[],"return_url":null,"webhook_url":null,"language":"ar","expires_in":null,' +
  '"metadata":{},"options":{},"idempotency_key":null,"on_behalf_of":null}';

const oldIntentCustomer = '{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"}';

/** Store an open intent as 0.2 wrote it (no routing decision). */
async function insertOldIntent(knex: Knex, reference: string): Promise<bigint> {
  const now = new Date();
  await knex(store.Intents).insert({
    tenant_id: '',
    reference,
    amount_minor: 100000,
    currency: 'EGP',
    status: 'open',
    customer: oldIntentCustomer,
    items: '[]',
    metadata: '{}',
    options: oldIntentRequest,
    beneficiary_id: '',
    created_at: now,
    updated_at: now,
  });
  return idOf(knex, store.Intents, reference);
}

describe('upgrade scenarios', () => {
  it('S-UPG-001 a 0.1 database upgrades with its payments', { timeout: TIMEOUT }, async () => {
    scenario('S-UPG-001');
    await releaseDatabases('2026_12_18', async (knex) => {
      const central = await insertOldPayment(knex, 'tenant_key', '', 'pay_old_central', 'pending');
      const tenant = await insertOldPayment(knex, 'tenant_key', '7', 'pay_old_tenant', 'paid');
      const now = new Date();
      await knex(store.Receipts).insert({
        tenant_key: '',
        provider: 'fake',
        event_key: 'evt_old',
        status: 'processed',
        attempts: 1,
        event: '{}',
        created_at: now,
        updated_at: now,
      });

      // Upgrade: the harness runs the current migrations; only the newer ones are pending.
      const h = await newHarness(knex);
      const owners = (await h.db.table(store.Events).select('tenant_id').orderBy('id')) as { tenant_id: string }[];
      expect(owners.map((o) => o.tenant_id)).toEqual(['', '7']);

      const payments = h.payments();
      const old = await find(h, 'pay_old_central');
      expect(old.id).toBe(central);
      expect(old.tenantId).toBe('');
      expect(old.needsReview).toBe(false);
      const theirs = await payments.scope(tenantScope('7')).findOrFail('pay_old_tenant', h.context);
      expect(theirs.id).toBe(tenant);
      expect(theirs.status).toBe('paid');
      expect(await payments.find('pay_old_tenant', h.context), "the central scope sees tenant 7's payment").toBeNull();

      // A 0.1 payment still settles through a webhook.
      const response = await payments.handleWebhook('fake', paidWebhook('pay_old_central', egp(25000)), h.context);
      expectStatus(response.status, 200, 'webhook');
      const settled = await find(h, 'pay_old_central');
      expect(settled.status).toBe('paid');
      expect(settled.paid).toEqual(egp(25000));
      expect((await payments.history('pay_old_central', h.context)).length).toBe(2);
      expect((await payments.outbox('pay_old_central', h.context)).length).toBe(1);

      // A new payment works next to them.
      expect((await h.checkout(1000)).payment.tenantId).toBe('');
      expect((await h.receipts())[0]!.eventKey.startsWith('evt_old')).toBe(true);
    });
  });

  it('S-UPG-002 a 0.2 database upgrades with its open intents', { timeout: TIMEOUT }, async () => {
    scenario('S-UPG-002');
    await releaseDatabases('2026_12_19', async (knex) => {
      const id = await insertOldIntent(knex, 'pi_old_open');
      await insertOldPayment(knex, 'tenant_id', '', 'pay_old_02', 'pending');

      // Upgrade: the harness runs the current migrations; only the 0.3 ones are pending.
      const h = await newHarness(knex);
      const payments = h.payments();
      let intent = await payments.intent('pi_old_open', h.context);
      expect(intent).not.toBeNull();
      expect(intent!.id).toBe(id);
      expect(intent!.rulesHash).toBeNull();
      const old = await find(h, 'pay_old_02');
      expect(old.baseAmount).toBeNull();
      expect(old.routingRule).toBeNull();

      // With no rules, the old intent routes exactly as before.
      expect(await payments.decision('pi_old_open', h.context)).toBeNull();
      for (const option of await payments.options('pi_old_open', h.context)) {
        expect(option.role).toBeUndefined();
        expect(option.rate).toBeUndefined();
      }

      // With rules, it is decided the next time it is used (its stored snapshot was NULL).
      const rules = parseRuleSet(`{ "version": "1", "rules": [
        { "id": "abroad", "kind": "route",
          "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
          "then": { "gateways": [ { "gateway": "fake" } ] } } ] }`);
      h.egypay.setRulesSources(newStaticRules().central(rules));
      const started = await payments.execute('pi_old_open', newSelection('fake'), h.context);
      expect(started.payment.routingRule).toBe('abroad');
      intent = await payments.intent('pi_old_open', h.context);
      expect(intent!.country).toBe('DE');
      expect(intent!.rulesHash).not.toBeNull();
    });
  });
});
