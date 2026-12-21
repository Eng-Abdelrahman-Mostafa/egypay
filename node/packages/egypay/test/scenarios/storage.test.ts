/** Port of go/scenarios_storage_test.go. */
import type { Knex } from 'knex';
import { describe, expect, it } from 'vitest';
import { fromEnv, mapEnv } from '../../src/config.js';
import { Database } from '../../src/db/database.js';
import { paidWebhook, webhook } from '../../src/drivers/fake.js';
import { type EgypayEvent, type EventDispatcher, PaymentSucceeded } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { type Ctx, withDatabase } from '../../src/gateway/ctx.js';
import { egp } from '../../src/gateway/money.js';
import { Egypay, noopLogger } from '../../src/manager.js';
import { centralMigrations, migrate, tenantMigrations } from '../../src/migrations/index.js';
import { Package } from '../../src/package.js';
import type { Payments } from '../../src/payments.js';
import { ScopeCentral, StaticTenants, type TenantData, currentTenant, tenantScope, withTenant } from '../../src/scope.js';
import type { TenantDatabases } from '../../src/storage.js';
import * as store from '../../src/store/store.js';
import { config, engines, env, newClock } from '../../src/testing/egypaytest.js';
import { ENGINES, type Engine, freshDatabase as freshDb, server } from '../../src/testing/testdb.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus, refundOf } from './helpers.js';

/** A tenancy with a database per tenant: each tenant's egypay data and its own database. */
class IsolatedTenants implements TenantDatabases {
  constructor(
    readonly data: Map<string, TenantData>,
    readonly databases: Map<string, Database>,
  ) {}

  tenant(_ctx: Ctx, id: string): TenantData | undefined {
    return this.data.get(id);
  }

  tenants(): string[] {
    return [...this.data.keys()].sort();
  }

  tenantDatabase(_ctx: Ctx, id: string): Database | null {
    return this.databases.get(id) ?? null;
  }
}

/** Who saw a PaymentSucceeded: the payment's owner and the tenant the listener ran in ('' outside any tenant). */
interface Sighting {
  owner: string;
  scope: string;
}

/** Records the owner and tenant scope of every PaymentSucceeded. */
class ScopeListener implements EventDispatcher {
  readonly seen = new Map<string, Sighting[]>();

  dispatch(event: EgypayEvent, ctx: Ctx): void {
    if (event instanceof PaymentSucceeded) {
      const list = this.seen.get(event.payment.reference) ?? [];
      list.push({ owner: event.payment.tenantId, scope: currentTenant(ctx) ?? '' });
      this.seen.set(event.payment.reference, list);
    }
  }

  /** Who saw reference succeed, sorted. */
  of(reference: string): Sighting[] {
    return [...(this.seen.get(reference) ?? [])].sort((a, b) =>
      a.owner !== b.owner ? (a.owner < b.owner ? -1 : 1) : a.scope < b.scope ? -1 : a.scope > b.scope ? 1 : 0,
    );
  }
}

async function tableRows(knex: Knex, table: string): Promise<number> {
  const row = (await knex(table).count({ n: '*' }).first()) as { n: unknown };
  return Number(row.n);
}

async function hasTable(knex: Knex, table: string): Promise<boolean> {
  try {
    await knex(table).count({ n: '*' });
    return true;
  } catch {
    return false;
  }
}

/** A manager with a central database and tenant acme's own database (fake secret "tenant-secret"). */
interface DatabasePerTenant {
  e: Egypay;
  central: Knex;
  acme: Knex;
  acmeDb: Database;
  listener: ScopeListener;
  ctx: Ctx;
  cleanup: () => Promise<void>;
}

async function newDatabasePerTenant(
  engine: Engine,
  extra: Record<string, string>,
  migrateCentral: boolean,
  migrateTenant: boolean,
): Promise<DatabasePerTenant | null> {
  if (server(engine) === undefined) return null;
  const ctx = newClock(new Date(Date.UTC(2026, 0, 15, 10, 0, 0))).context();
  const central = await freshDb(engine);
  const acme = await freshDb(engine);
  const cleanup = async () => {
    await central.cleanup();
    await acme.cleanup();
  };
  try {
    if (migrateCentral) await migrate(central.knex, centralMigrations());
    if (migrateTenant) await migrate(acme.knex, tenantMigrations(), { tenant: 'acme' });
  } catch (error) {
    await cleanup();
    throw error;
  }
  const listener = new ScopeListener();
  const acmeDb = new Database(acme.knex);
  const tenants = new IsolatedTenants(
    new Map([['acme', { default: 'fake', drivers: { fake: { secret: 'tenant-secret' } } }]]),
    new Map([['acme', acmeDb]]),
  );
  const e = new Egypay(config(extra)).setDatabase(new Database(central.knex)).setEvents(listener).setLogger(noopLogger).setTenancy(tenants);
  e.fake('fake');
  return { e, central: central.knex, acme: acme.knex, acmeDb, listener, ctx, cleanup };
}

async function eachEngine(
  extra: Record<string, string>,
  migrateCentral: boolean,
  migrateTenant: boolean,
  fn: (d: DatabasePerTenant) => Promise<void>,
): Promise<void> {
  for (const engine of ENGINES) {
    const d = await newDatabasePerTenant(engine, extra, migrateCentral, migrateTenant);
    if (d === null) continue;
    try {
      await fn(d);
    } catch (error) {
      if (error instanceof Error) error.message = `[${engine}] ${error.message}`;
      throw error;
    } finally {
      await d.cleanup();
    }
  }
}

/** Check out 40000 centrally on acme's behalf. */
async function collectFor(ctx: Ctx, central: Payments): Promise<string> {
  const request = newCheckoutRequest(egp(40000));
  request.on_behalf_of = 'acme';
  const started = await central.checkout('fake', request, ctx);
  expect(started.payment.beneficiaryId).toBe('acme');
  return started.payment.reference;
}

function expectSightings(got: Sighting[]): void {
  expect(got).toEqual([
    { owner: '', scope: '' },
    { owner: 'acme', scope: 'acme' },
  ]);
}

describe('storage scenarios', () => {
  it('S-TEN-003 a checkout in a tenant uses the central tables', { timeout: TIMEOUT }, async () => {
    scenario('S-TEN-003');
    await eachEngine({}, true, false, async (d) => {
      expect(d.e.config().storage).toBe('central');
      // Inside acme, whose context is bound to acme's own database.
      const acme = withTenant(withDatabase(d.ctx, d.acmeDb), 'acme');
      const payments = d.e.payments();
      const started = await payments.checkout('fake', newCheckoutRequest(egp(7500)), acme);
      expect(started.payment.tenantId).toBe('acme');
      const found = await payments.find(started.payment.reference, acme);
      expect(found?.id).toBe(started.payment.id);
      expect(await tableRows(d.central, store.Transactions)).toBe(1);
      expect(await hasTable(d.acme, store.Transactions)).toBe(false);
    });
  });

  it('S-TEN-004 scoped storage follows the tenant connection', { timeout: TIMEOUT }, async () => {
    scenario('S-TEN-004');
    // Leaving the migrations out of the central ones selects scoped storage.
    const pkg = new Package({ withoutMigrations: true, env: mapEnv(env()) });
    expect(pkg.egypay.config().storage).toBe('scoped');
    await eachEngine({ EGYPAY_STORAGE: 'scoped' }, false, true, async (d) => {
      const acme = withTenant(d.ctx, 'acme');
      const started = await d.e.payments().checkout('fake', newCheckoutRequest(egp(7500)), acme);
      expect(started.payment.tenantId).toBe('acme');
      expect(await tableRows(d.acme, store.Transactions)).toBe(1);
      expect(await hasTable(d.central, store.Transactions)).toBe(false);
      // Its webhook settles it in acme's database.
      const hook = webhook('tenant-secret', {
        event_id: 'evt_' + started.payment.reference,
        reference: started.payment.reference,
        status: 'paid',
        amount_minor: 7500,
        currency: 'EGP',
      });
      const response = await d.e.payments().scope(tenantScope('acme')).handleWebhook('fake', hook, acme);
      expectStatus(response.status, 200, 'tenant webhook');
      expect((await d.e.payments().findOrFail(started.payment.reference, acme)).status).toBe('paid');
      expect(await tableRows(d.acme, store.Receipts)).toBe(1);
    });
  });

  it('S-TEN-005 storage comes from the environment', async () => {
    scenario('S-TEN-005');
    expect(fromEnv(mapEnv({ EGYPAY_STORAGE: 'scoped' })).storage).toBe('scoped');
    // And through an application: the package reads the application's environment.
    const pkg = new Package({ env: mapEnv({ ...env(), EGYPAY_STORAGE: 'scoped' }) });
    expect(pkg.egypay.config().storage).toBe('scoped');
  });

  it('S-TEN-006 central storage is the default', async () => {
    scenario('S-TEN-006');
    expect(fromEnv(mapEnv({})).storage).toBe('central');
    expect(config().storage).toBe('central');
    const pkg = new Package({ env: mapEnv(env()) });
    expect(pkg.egypay.config().storage).toBe('central');
  });

  it('S-BEHALF-001 mirrored and announced in the tenant scope', { timeout: TIMEOUT }, async () => {
    scenario('S-BEHALF-001');
    await engines(null, async (h) => {
      const listener = new ScopeListener();
      h.egypay.setEvents(listener).setTenancy(new StaticTenants({ acme: null }));
      const central = h.payments().scope(ScopeCentral);
      const reference = await collectFor(h.context, central);
      const theirs = central.scope(tenantScope('acme'));
      const mirror = await theirs.findOrFail(reference, h.context);
      expect(store.isMirror(mirror)).toBe(true);
      expect(mirror.status).toBe('pending');
      expect(mirror.mirrorOf).toBe(reference);

      const paid = paidWebhook(reference, egp(40000));
      expectStatus((await central.handleWebhook('fake', paid, h.context)).status, 200, 'central webhook');
      expect((await central.findOrFail(reference, h.context)).status).toBe('paid');
      expect((await theirs.findOrFail(reference, h.context)).status).toBe('paid');
      expectSightings(listener.of(reference));

      // The mirror can't be settled, refunded or marked on its own.
      expectStatus((await theirs.handleWebhook('fake', paid, h.context)).status, 401, 'tenant webhook (no fake account)');
      await expectCode(theirs.refund(reference, refundOf(100, ''), h.context), 'invalid_state');
      await expectCode(theirs.mark(reference, 'refunded', 'no', h.context), 'invalid_state');

      // A central refund reaches the mirror.
      await central.refund(reference, refundOf(40000, ''), h.context);
      expect((await theirs.findOrFail(reference, h.context)).status).toBe('refunded');
      expectSightings(listener.of(reference));
    });
  });

  it('S-BEHALF-002 only the central application collects', { timeout: TIMEOUT }, async () => {
    scenario('S-BEHALF-002');
    await engines(null, async (h) => {
      h.egypay.setTenancy(new StaticTenants({ acme: null }));
      const central = h.payments().scope(ScopeCentral);
      let request = newCheckoutRequest(egp(1000));
      request.on_behalf_of = '999999';
      await expectCode(central.checkout('fake', request, h.context), 'not_found');

      request = newCheckoutRequest(egp(1000));
      request.on_behalf_of = 'acme';
      await expectCode(central.scope(tenantScope('acme')).checkout('fake', request, withTenant(h.context, 'acme')), 'invalid_request');
      expect(await h.count(store.Transactions)).toBe(0);
    });
  });

  it('S-BEHALF-004 the mirror lives in the tenant database', { timeout: TIMEOUT }, async () => {
    scenario('S-BEHALF-004');
    await eachEngine({ EGYPAY_STORAGE: 'scoped' }, true, true, async (d) => {
      const central = d.e.payments().scope(ScopeCentral);
      const reference = await collectFor(d.ctx, central);
      const theirs = central.scope(tenantScope('acme'));
      expect(store.isMirror(await theirs.findOrFail(reference, d.ctx))).toBe(true);
      const response = await central.handleWebhook('fake', paidWebhook(reference, egp(40000)), d.ctx);
      expectStatus(response.status, 200, 'central webhook');
      expect((await theirs.findOrFail(reference, d.ctx)).status).toBe('paid');
      // Two databases, one row each.
      expect(await tableRows(d.acme, store.Transactions)).toBe(1);
      expect(await tableRows(d.central, store.Transactions)).toBe(1);
      expectSightings(d.listener.of(reference));
    });
  });
});
