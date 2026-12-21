/** Port of go/scenarios_tenancy_test.go. */
import { describe, expect, it } from 'vitest';
import { paidWebhook, testSecret, webhook } from '../../src/drivers/fake.js';
import { PaymentSucceeded, WebhookRejected } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { egp } from '../../src/gateway/money.js';
import { StaticTenants, TenantCredentials, type TenantData, withTenant } from '../../src/scope.js';
import { engines } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus } from './helpers.js';

/** A tenant's egypay data with its own fake secret. */
function tenantData(secret: string): TenantData {
  return { default: 'fake', drivers: { fake: { secret } } };
}

describe('tenancy scenarios', () => {
  it('S-TEN-001 each tenant is verified with its own secret', { timeout: TIMEOUT }, async () => {
    scenario('S-TEN-001');
    await engines(null, async (h) => {
      const tenants = new StaticTenants({ acme: tenantData('acme-secret'), globex: tenantData('globex-secret') });
      h.egypay.setTenancy(tenants);
      const acme = withTenant(h.context, 'acme');
      const started = await h.payments().checkout('', newCheckoutRequest(egp(9000)), acme);
      const reference = started.payment.reference;
      expect(started.payment.tenantId).toBe('acme');
      expect(h.payments().webhookUrl('fake', acme)).toBe('https://shop.test/egypay/webhooks/fake/acme');
      const payload = {
        event_id: 'evt_' + reference + '_paid',
        reference,
        transaction_id: 'txn_' + reference,
        status: 'paid',
        amount_minor: 9000,
        currency: 'EGP',
      };
      expectStatus((await h.post('/egypay/webhooks/fake/acme', webhook(testSecret, payload))).status, 401, 'central secret to acme');
      expectStatus((await h.post('/egypay/webhooks/fake/acme', webhook('globex-secret', payload))).status, 401, 'globex secret to acme');
      expect(h.events.count(WebhookRejected)).toBe(2);
      expectStatus((await h.post('/egypay/webhooks/fake/globex', webhook('globex-secret', payload))).status, 200, 'globex');
      expectStatus((await h.post('/egypay/webhooks/fake', webhook(testSecret, payload))).status, 200, 'central');
      expect(h.events.count(PaymentSucceeded), 'a tenant that does not own the payment settled it').toBe(0);
      expectStatus((await h.post('/egypay/webhooks/fake/acme', webhook('acme-secret', payload))).status, 200, 'acme');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expect((await h.payments().findOrFail(reference, acme)).status).toBe('paid');
      expect(await h.payments().find(reference, h.context), "the central application sees acme's payment").toBeNull();
      expectStatus((await h.post('/egypay/webhooks/fake/999999', webhook('acme-secret', payload))).status, 404, 'unknown tenant');
    });
  });

  it('S-TEN-002 no fallback to the central account', { timeout: TIMEOUT }, async () => {
    scenario('S-TEN-002');
    await engines(null, async (h) => {
      const tenants = new StaticTenants({ bare: null });
      h.egypay.setTenancy(tenants);
      const driver = await h.egypay.driverFor('bare', 'fake', h.context);
      await expectCode(Promise.resolve().then(() => driver.config().secret('secret')), 'not_configured');

      const fallback = new TenantCredentials(tenants, true);
      const config = await fallback.resolve(h.context, 'bare', 'fake', h.egypay.config());
      expect(config.secret('secret')).toBe(testSecret);

      const bare = withTenant(h.context, 'bare');
      h.egypay.resolveCredentialsWith(fallback);
      const reference = (await h.payments().checkout('fake', newCheckoutRequest(egp(1000)), bare)).payment.reference;
      h.egypay.resolveCredentialsWith(new TenantCredentials(tenants));
      expectStatus((await h.post('/egypay/webhooks/fake/bare', paidWebhook(reference, egp(1000)))).status, 401, 'central secret to the bare tenant');
    });
  });

  it('S-BEHALF-003 a failing listener is retried from the outbox', { timeout: TIMEOUT }, async () => {
    scenario('S-BEHALF-003');
    await engines(null, async (h) => {
      h.egypay.setTenancy(new StaticTenants({ acme: null }));
      const reference = (await h.checkout(6000)).payment.reference;
      h.fake.setStatus(reference, 'paid');
      h.events.failOn(PaymentSucceeded, new Error('listener down'));
      const payment = await h.payments().sync(reference, h.context);
      expect(payment?.status).toBe('paid');
      let rows = await h.outboxRows();
      expect(rows.length).toBe(1);
      expect(rows[0]!.status).toBe('pending');
      expect(rows[0]!.lastError).not.toBeNull();
      expect(h.events.count(PaymentSucceeded), 'the failing listener recorded the event').toBe(0);
      h.events.failOn(PaymentSucceeded, null);
      let result = await h.payments().deliverOutbox(-60_000, 10, h.context);
      expect(result).toEqual({ tried: 1, delivered: 1 });
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      rows = await h.outboxRows();
      expect(rows[0]!.status).toBe('delivered');
      result = await h.payments().deliverOutbox(-60_000, 10, h.context);
      expect(result.tried).toBe(0);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
    });
  });
});
