/** Port of go/scenarios_upgrade_test.go. */
import type { Knex } from 'knex';
import { describe, expect, it } from 'vitest';
import { paidWebhook } from '../../src/drivers/fake.js';
import { egp } from '../../src/gateway/money.js';
import { allMigrations, migrate, type Migration } from '../../src/migrations/index.js';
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

  // Needs the intents service (Payments.intent/decision/options/execute and routing.parseRuleSet),
  // which is ported with intents.go.
  it.skip('S-UPG-002 a 0.2 database upgrades with its open intents', () => {
    scenario('S-UPG-002');
  });
});
