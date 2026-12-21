/** Port of go/scenarios_routing_ext_test.go. */
import { describe, expect, it } from 'vitest';
import { paidWebhook, testSecret } from '../../src/drivers/fake.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { egp } from '../../src/gateway/money.js';
import { CENTRAL_OWNER } from '../../src/gateway/scope.js';
import { newSelection } from '../../src/intents.js';
import { migrate, settingsTableMigrations } from '../../src/migrations/index.js';
import { ScopeCentral, StaticTenants, tenantScope } from '../../src/scope.js';
import { newDatabaseSettings } from '../../src/settings-provider.js';
import { config, engines } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, parallel, raceTasks, routingArea } from './helpers.js';

const egpOrder = (minor: number) => newCheckoutRequest(egp(minor));

describe('routing scenarios (extended)', () => {
  it('S-CONC-009 two paid attempts of one intent pay it once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-009');
    await engines(routingArea, async (h) => {
      h.fake = h.egypay.fake('fake');
      h.egypay.fake('backup');
      h.egypay.fake('spare');
      const payments = h.payments();
      const intent = await payments.createIntent(egpOrder(7000), h.context);
      const first = await payments.execute(intent.reference, newSelection('fake'), h.context);
      const second = await payments.execute(intent.reference, newSelection('backup'), h.context);
      const attempts = [first, second];

      const statuses: number[] = new Array(raceTasks).fill(0);
      await parallel(raceTasks, async (i) => {
        const attempt = attempts[i % 2];
        const webhook = paidWebhook(attempt.payment.reference, egp(7000));
        statuses[i] = (await h.payments().handleWebhook(attempt.payment.provider, webhook, h.context)).status;
      });
      for (const status of statuses) expect(status, `statuses ${statuses.join(',')}`).toBe(200);

      const stored = await payments.attempts(intent.reference, h.context);
      expect(stored.length).toBe(2);
      const paid = await payments.intent(intent.reference, h.context);
      expect(paid!.status).toBe('paid');
      expect(paid!.paidTransactionId).not.toBeNull();
      const flagged: bigint[] = [];
      for (const attempt of stored) {
        expect(attempt.status, `attempt ${attempt.reference}`).toBe('paid');
        if (attempt.needsReview) flagged.push(attempt.id);
      }
      expect(flagged.length, `flagged ${flagged.join(',')}`).toBe(1);
      expect(flagged[0]).not.toBe(paid!.paidTransactionId);
    });
  });

  it('S-SET-002 the routing order is a setting per owner', { timeout: TIMEOUT }, async () => {
    scenario('S-SET-002');
    const settingsConfig = () =>
      config({
        EGYPAY_DRIVERS: 'backup',
        EGYPAY_BACKUP_DRIVER: 'fake',
        EGYPAY_BACKUP_SECRET: testSecret,
        EGYPAY_ROUTE: 'fake,backup',
      });
    await engines(settingsConfig, async (h) => {
      h.egypay.fake('fake');
      h.egypay.fake('backup');
      // The tenant's own accounts for both gateways (its tenant data).
      h.egypay.setTenancy(
        new StaticTenants({ acme: { drivers: { fake: { secret: testSecret }, backup: { secret: testSecret } } } }),
      );
      await migrate(h.knex, settingsTableMigrations());
      const provider = newDatabaseSettings();
      h.egypay.setSettingsProviders(provider);
      const ctx = h.dbContext();
      await provider.put(ctx, 'acme', 'egypay', 'route', ['backup', 'fake'], false);
      // The central application caps the primary for everyone (a locked value).
      await provider.put(ctx, CENTRAL_OWNER, 'egypay', 'gateways', { fake: { max_minor: 5000 } }, true);
      expect((await provider.load(ctx, 'acme', 'egypay')).size, "the tenant's settings").toBeGreaterThan(0);

      const central = h.payments().scope(ScopeCentral);
      expect((await central.checkoutRouted(egpOrder(1000), null, h.context)).payment.provider, 'central 1000').toBe('fake');
      const theirs = central.scope(tenantScope('acme'));
      const p = (await theirs.checkoutRouted(egpOrder(1000), null, h.context)).payment;
      expect(p.provider, 'acme 1000').toBe('backup');
      expect(p.tenantId).toBe('acme');
      // Over the central cap: the primary is skipped.
      expect((await central.checkoutRouted(egpOrder(6000), null, h.context)).payment.provider, 'central 6000').toBe('backup');
    });
  });
});
