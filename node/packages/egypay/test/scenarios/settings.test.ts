/** Port of go/scenarios_settings_test.go. */
import { describe, expect, it } from 'vitest';
import { Database } from '../../src/db/database.js';
import { paidWebhook, testSecret, webhook } from '../../src/drivers/fake.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import type { Ctx } from '../../src/gateway/ctx.js';
import { encodeJson } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import { CENTRAL_OWNER, type Owner } from '../../src/gateway/scope.js';
import { migrate, settingsTableMigrations, tenantMigrations } from '../../src/migrations/index.js';
import { ScopeCentral, StaticTenants, tenantScope } from '../../src/scope.js';
import { type DatabaseSettings, newDatabaseSettings, newSettingsCredentials } from '../../src/settings-provider.js';
import { newCredentialMap } from '../../src/settings/credentials.js';
import { type Crypt, newCrypt } from '../../src/settings/crypt.js';
import type { TenantDatabases } from '../../src/storage.js';
import { engines, fresh, type Harness } from '../../src/testing/egypaytest.js';
import { freshDatabase } from '../../src/testing/testdb.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus } from './helpers.js';

const fakeSettingsGroup = 'payment_gateway_fake';

/**
 * Migrate the settings table next to egypay's and make the fake gateway's credentials come from
 * settings group payment_gateway_fake (decrypted with the application's APP_KEY): the webhook
 * secret (encrypted), the label, the mode and whether it is enabled.
 */
async function settingsArea(h: Harness, provider: DatabaseSettings): Promise<void> {
  await migrate(h.knex, settingsTableMigrations());
  const credentials = newSettingsCredentials(provider);
  credentials.map(
    'fake',
    newCredentialMap(fakeSettingsGroup).encrypted('secret', 'webhook_secret').field('label', 'display_name').modeField('environment').enabledField('is_active'),
  );
  h.egypay.resolveCredentialsWith(credentials);
}

function putSetting(ctx: Ctx, provider: DatabaseSettings, owner: Owner, group: string, name: string, value: unknown): Promise<void> {
  return provider.put(ctx, owner, group, name, value, false);
}

/**
 * The application key of the Laravel encryption vectors (spec/fixtures/laravel-crypt.json), as the
 * settings area of the scenarios specifies.
 */
const settingsAppKey = 'base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=';

/**
 * Set the application key (APP_KEY) the settings reader decrypts with for the duration of fn,
 * and give fn the same key for writing rows as Laravel would.
 */
async function withSettingsCrypt(fn: (crypt: Crypt) => Promise<void>): Promise<void> {
  const names = ['APP_KEY', 'APP_PREVIOUS_KEYS', 'APP_CIPHER'] as const;
  const saved = names.map((n) => process.env[n]);
  process.env.APP_KEY = settingsAppKey;
  process.env.APP_PREVIOUS_KEYS = '';
  process.env.APP_CIPHER = '';
  try {
    await fn(newCrypt(settingsAppKey));
  } finally {
    names.forEach((n, i) => {
      if (saved[i] === undefined) delete process.env[n];
      else process.env[n] = saved[i];
    });
  }
}

/** Tenants each with a database of its own. */
class OwnDatabaseTenants extends StaticTenants implements TenantDatabases {
  constructor(
    data: Record<string, null>,
    readonly databases: Map<string, Database>,
  ) {
    super(data);
  }

  tenantDatabase(_ctx: Ctx, id: string): Database | null {
    return this.databases.get(id) ?? null;
  }
}

describe('settings scenarios', () => {
  it('S-SET-001 central and tenant accounts come from their own rows', { timeout: TIMEOUT }, async () => {
    scenario('S-SET-001');
    await engines(null, async (h) => {
      h.egypay.setTenancy(new StaticTenants({ acme: null }));
      await withSettingsCrypt(async (crypt) => {
        const provider = newDatabaseSettings();
        await settingsArea(h, provider);
        const ctx = h.dbContext();
        const acme = 'acme';

        // The admin screens wrote these (secrets encrypted with the application key).
        await putSetting(ctx, provider, CENTRAL_OWNER, fakeSettingsGroup, 'webhook_secret', crypt.encrypt(testSecret));
        await putSetting(ctx, provider, CENTRAL_OWNER, fakeSettingsGroup, 'environment', 'sandbox');
        await putSetting(ctx, provider, CENTRAL_OWNER, fakeSettingsGroup, 'is_active', true);
        // Written with Crypt::encryptString (no PHP serialization): read as is.
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'webhook_secret', crypt.encryptString('acme-secret'));
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'environment', 'production');
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'is_active', '1');
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'display_name', 'Acme cards');

        const central = h.payments().scope(ScopeCentral);
        const theirs = h.payments().scope(tenantScope('acme'));
        const driver = await theirs.driverFor(acme, 'fake', h.context);
        expect(driver.config().mode, "acme's driver mode").toBe('live');
        expect(driver.config().label()).toBe('Acme cards');
        const centralDriver = await central.driverFor(CENTRAL_OWNER, 'fake', h.context);
        expect(centralDriver.config().mode, 'the central driver is live').not.toBe('live');

        const mine = (await central.checkout('fake', newCheckoutRequest(egp(1000)), h.context)).payment.reference;
        const theirPayment = (await theirs.checkout('fake', newCheckoutRequest(egp(2000)), h.context)).payment;
        expect(theirPayment.tenantId).toBe('acme');
        const reference = theirPayment.reference;

        // Each webhook verifies with its owner's secret only.
        expectStatus((await h.post('/egypay/webhooks/fake/acme', paidWebhook(reference, egp(2000)))).status, 401, 'central secret to acme');
        const signed = webhook('acme-secret', { reference, status: 'paid', amount_minor: 2000, currency: 'EGP' });
        expectStatus((await h.post('/egypay/webhooks/fake/acme', signed)).status, 200, "acme's secret");
        expect((await theirs.findOrFail(reference, h.context)).status).toBe('paid');
        expectStatus((await h.post('/egypay/webhooks/fake', paidWebhook(mine, egp(1000)))).status, 200, 'central');
        expect((await central.findOrFail(mine, h.context)).status).toBe('paid');

        // Switched off in the admin: no new checkouts.
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'is_active', false);
        await expectCode(theirs.checkout('fake', newCheckoutRequest(egp(3000)), h.context), 'unavailable');

        // A plaintext value where a ciphertext belongs is a configuration error, not a key.
        await putSetting(ctx, provider, acme, fakeSettingsGroup, 'webhook_secret', 'not-encrypted');
        await expectCode(theirs.driverFor(acme, 'fake', h.context), 'config');
      });
    });
  });

  it('S-SET-003 a tenant account in its own database settings table', { timeout: TIMEOUT }, async () => {
    scenario('S-SET-003');
    // Database-per-tenant isolation with SQLite files, as the scenario states.
    const h = (await fresh('sqlite', null))!;
    const own = await freshDatabase('sqlite');
    try {
      // egypay's tenant migrations plus the settings table, in the tenant's database.
      await migrate(own.knex, [...tenantMigrations(), ...settingsTableMigrations()], { tenant: 'acme' });
      const ownDb = new Database(own.knex);
      const tenants = new OwnDatabaseTenants({ acme: null }, new Map([['acme', ownDb]]));
      h.egypay.setTenancy(tenants);
      await withSettingsCrypt(async (crypt) => {
        const provider = newDatabaseSettings().tenantDatabases(tenants);
        await settingsArea(h, provider);
        const acme = 'acme';
        await putSetting(h.dbContext(), provider, acme, fakeSettingsGroup, 'webhook_secret', crypt.encrypt('acme-own-db'));
        await putSetting(h.dbContext(), provider, acme, fakeSettingsGroup, 'environment', 'test');
        await putSetting(h.dbContext(), provider, acme, fakeSettingsGroup, 'is_active', true);

        // The rows are in the tenant's database.
        const row = (await own.knex('settings').count({ n: '*' }).first()) as { n: unknown };
        expect(Number(row.n), "settings rows in acme's database").toBe(3);
        expect(await h.count('settings'), 'settings rows in the central database').toBe(0);

        const theirs = h.payments().scope(tenantScope('acme'));
        const reference = (await theirs.checkout('fake', newCheckoutRequest(egp(2500)), h.context)).payment.reference;
        expectStatus((await h.post('/egypay/webhooks/fake/acme', paidWebhook(reference, egp(2500)))).status, 401, 'the test secret');
        const signed = webhook('acme-own-db', { reference, status: 'paid', amount_minor: 2500, currency: 'EGP' });
        expectStatus((await h.post('/egypay/webhooks/fake/acme', signed)).status, 200, "acme's own secret");
        expect((await theirs.findOrFail(reference, h.context)).status).toBe('paid');
      });
    } finally {
      await own.cleanup();
      await h.close();
    }
  });

  it('S-SET-004 MyFatoorah credentials come from the settings table', { timeout: TIMEOUT }, async () => {
    scenario('S-SET-004');
    await engines(null, async (h) => {
      const group = 'payment_gateway_myfatoorah';
      await withSettingsCrypt(async (crypt) => {
        const provider = newDatabaseSettings();
        await migrate(h.knex, settingsTableMigrations());
        const credentials = newSettingsCredentials(provider);
        credentials.map(
          'myfatoorah',
          newCredentialMap(group)
            .encrypted('api_key', 'token')
            .encrypted('webhook_secret', 'webhook_secret')
            .field('country', 'country')
            .modeField('environment')
            .enabledField('is_active'),
        );
        h.egypay.resolveCredentialsWith(credentials);
        const ctx = h.dbContext();
        const rows: [string, unknown][] = [
          ['token', crypt.encrypt('mf-token')],
          ['webhook_secret', crypt.encrypt('mf-secret')],
          ['country', 'SAU'],
          ['environment', 'production'],
          ['is_active', true],
        ];
        for (const [name, value] of rows) await putSetting(ctx, provider, CENTRAL_OWNER, group, name, value);
        const payments = h.payments().scope(ScopeCentral);
        const config = (await payments.driverFor(CENTRAL_OWNER, 'myfatoorah', h.context)).config();
        expect(config.mode).toBe('live');
        expect(config.isEnabled()).toBe(true);
        expect(config.get('country')).toBe('SAU');
        expect(config.secret('api_key')).toBe('mf-token');
        expect(config.secret('webhook_secret')).toBe('mf-secret');
      });
    });
  });

  it('database settings keep locks and tenant rows apart', { timeout: TIMEOUT }, async () => {
    await engines(null, async (h) => {
      await migrate(h.knex, settingsTableMigrations());
      const provider = newDatabaseSettings().connection(h.db);
      const ctx = h.context;
      await provider.put(ctx, CENTRAL_OWNER, 'egypay', 'gateways', { fake: { max_minor: 5000 } }, true);
      await putSetting(ctx, provider, 'acme', 'egypay', 'route', ['backup', 'fake']);
      await putSetting(ctx, provider, 'acme', 'egypay', 'route', ['fake']);
      await putSetting(ctx, provider, 'acme', 'egypay', 'route', ['fake']);
      const central = await provider.load(ctx, CENTRAL_OWNER, 'egypay');
      const gateways = central.get('gateways');
      expect(gateways?.locked).toBe(true);
      expect(encodeJson(gateways?.value)).toBe('{"fake":{"max_minor":5000}}');
      expect(central.size).toBe(1);
      const acme = await provider.load(ctx, 'acme', 'egypay');
      const route = acme.get('route');
      expect(route?.locked).toBe(false);
      expect(encodeJson(route?.value)).toBe('["fake"]');
      expect(acme.size).toBe(1);
      const row = (await h.db.table('settings').where('group', 'tenant:acme:egypay').count({ n: '*' }).first()) as { n: unknown };
      expect(Number(row.n), "acme's rows in the central table").toBe(1);
      await provider.forget(ctx, 'acme', 'egypay', 'route');
      expect((await provider.load(ctx, 'acme', 'egypay')).size, 'after forgetting').toBe(0);
    });
  });
});
