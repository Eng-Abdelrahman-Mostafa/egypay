/**
 * The migrations on every configured engine: a fresh run and an upgrade of a 0.1 database (the four
 * original tables, with rows in them) both end at the golden db.schema snapshot, and the runner
 * records what it ran the way Laravel does.
 */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  type Migration,
  allMigrations,
  centralMigrations,
  migrate,
  pendingMigrations,
  settingsTableMigrations,
  tenantMigrations,
} from '../src/migrations/index.js';
import { SPEC } from './conformance/vectors.js';
import { readSchema } from './support/schema.js';
import { ENGINES, type Engine, type FreshDatabase, fresh, server } from './support/testdb.js';

/** The migrations egypay 0.1 shipped. */
const MIGRATIONS_0_1 = [
  '2026_01_01_000001_create_payment_transactions_table',
  '2026_01_01_000002_create_payment_transaction_events_table',
  '2026_01_01_000003_create_payment_refunds_table',
  '2026_01_01_000004_create_payment_webhook_receipts_table',
];

function golden(engine: Engine): unknown {
  const suite = JSON.parse(readFileSync(join(SPEC, 'vectors', 'egypay', 'schema', `${engine}.json`), 'utf8'));
  return suite.cases[0].expected;
}

function v01(): Migration[] {
  return allMigrations().filter((m) => MIGRATIONS_0_1.includes(m.name));
}

const NOW = '2026-01-01 00:00:00';

async function insertPayment(db: FreshDatabase, owner: string, reference: string): Promise<void> {
  await db.knex('payment_transactions').insert({
    tenant_key: owner,
    provider: 'fake',
    driver: 'fake',
    reference,
    amount_minor: 25000,
    refunded_minor: 0,
    currency: 'EGP',
    status: 'pending',
    metadata: '{}',
    created_at: NOW,
    updated_at: NOW,
  });
  const row = await db.knex('payment_transactions').where('reference', reference).first('id');
  await db.knex('payment_transaction_events').insert({
    payment_transaction_id: row.id,
    to_status: 'pending',
    source: 'checkout',
    created_at: NOW,
  });
}

async function seed01(db: FreshDatabase): Promise<void> {
  await insertPayment(db, '', 'pay_old_central');
  await insertPayment(db, '7', 'pay_old_tenant');
  await db.knex('payment_webhook_receipts').insert({
    tenant_key: '',
    provider: 'fake',
    event_key: 'evt_old',
    status: 'processed',
    attempts: 1,
    event: '{}',
    created_at: NOW,
    updated_at: NOW,
  });
}

async function owners(db: FreshDatabase, table: string): Promise<string[]> {
  const rows = await db.knex(table).select('tenant_id').orderBy('id');
  return rows.map((r: { tenant_id: string }) => r.tenant_id);
}

async function batches(db: FreshDatabase): Promise<Record<string, number>> {
  const rows = await db.knex('migrations').select('migration', 'batch').orderBy('id');
  return Object.fromEntries(rows.map((r: { migration: string; batch: unknown }) => [r.migration, Number(r.batch)]));
}

async function withDatabase(engine: Engine, fn: (db: FreshDatabase) => Promise<void>): Promise<void> {
  const db = await fresh(engine);
  try {
    await fn(db);
  } finally {
    await db.cleanup();
  }
}

describe('migration sets', () => {
  it('central and tenant are the same set; settings is separate', () => {
    const names = (list: Migration[]) => list.map((m) => m.name);
    expect(names(tenantMigrations())).toEqual(names(centralMigrations()));
    expect(names(centralMigrations())).toHaveLength(14);
    expect(names(settingsTableMigrations())).toEqual(['2019_12_31_000001_create_settings_table']);
  });
});

for (const engine of ENGINES) {
  describe.skipIf(server(engine) === undefined)(`migrations on ${engine}`, () => {
    it('a fresh database matches the golden snapshot and is up to date', async () => {
      await withDatabase(engine, async (db) => {
        expect(await pendingMigrations(db.knex, centralMigrations())).toHaveLength(14);
        expect(await migrate(db.knex, settingsTableMigrations())).toBe(1);
        expect(await migrate(db.knex, centralMigrations())).toBe(14);
        expect(await readSchema(db.knex, engine, db.name)).toEqual(golden(engine));
        expect(await pendingMigrations(db.knex, centralMigrations())).toEqual([]);
        expect(await migrate(db.knex, centralMigrations())).toBe(0);
        const recorded = await batches(db);
        expect(recorded['2019_12_31_000001_create_settings_table']).toBe(1);
        expect(new Set(centralMigrations().map((m) => recorded[m.name]))).toEqual(new Set([2]));
      });
    });

    it('a 0.1 database upgrades to the golden snapshot with its rows', async () => {
      await withDatabase(engine, async (db) => {
        expect(await migrate(db.knex, v01())).toBe(4);
        await seed01(db);
        expect(await pendingMigrations(db.knex, centralMigrations())).toHaveLength(10);

        expect(await migrate(db.knex, settingsTableMigrations())).toBe(1);
        expect(await migrate(db.knex, centralMigrations())).toBe(10);
        expect(await readSchema(db.knex, engine, db.name)).toEqual(golden(engine));

        // The events took their payment's owner; central rows stay ''.
        expect(await owners(db, 'payment_transaction_events')).toEqual(['', '7']);
        expect(await owners(db, 'payment_transactions')).toEqual(['', '7']);
        const recorded = await batches(db);
        expect(recorded[MIGRATIONS_0_1[0]]).toBe(1);
        expect(recorded['2019_12_31_000001_create_settings_table']).toBe(2);
        expect(recorded['2026_12_19_000004_create_payment_routing_rules_table']).toBe(3);
      });
    });

    it("a tenant's 0.1 database gives the tenant its unowned rows", async () => {
      await withDatabase(engine, async (db) => {
        await migrate(db.knex, v01());
        await seed01(db);
        await migrate(db.knex, tenantMigrations(), { tenant: '9' });
        expect(await owners(db, 'payment_transactions')).toEqual(['9', '7']);
        expect(await owners(db, 'payment_webhook_receipts')).toEqual(['9']);
        expect(await owners(db, 'payment_transaction_events')).toEqual(['9', '7']);
      });
    });
  });
}
