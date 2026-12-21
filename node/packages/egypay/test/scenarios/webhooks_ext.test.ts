/** Port of go/scenarios_webhooks_ext_test.go. */
import { describe, expect, it } from 'vitest';
import { paidWebhook, testSecret, webhook } from '../../src/drivers/fake.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import type { Ctx } from '../../src/gateway/ctx.js';
import { errHttp } from '../../src/gateway/errors.js';
import { egp } from '../../src/gateway/money.js';
import type { Egypay } from '../../src/manager.js';
import type { JobDispatcher, ProcessWebhook } from '../../src/webhook.js';
import { configWith, engines } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectStatus, find } from './helpers.js';

/** Runs queued webhook processing at once, like Laravel's sync queue. */
class SyncWebhookQueue implements JobDispatcher {
  queued = 0;
  constructor(readonly e: Egypay) {}

  async dispatchWebhook(ctx: Ctx, job: ProcessWebhook): Promise<void> {
    this.queued++;
    // A failing job leaves its receipt failed for the retry command, as a failed queued job does.
    try {
      await job.run(this.e, ctx);
    } catch {
      // left failed
    }
  }
}

describe('webhook scenarios (extended)', () => {
  it('S-WH-005 queued processing and retries', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-005');
    await engines(configWith({ EGYPAY_WEBHOOK_QUEUE: 'true' }), async (h) => {
      const queue = new SyncWebhookQueue(h.egypay);
      h.egypay.setQueue(queue);
      const reference = (await h.checkout(4000)).payment.reference;
      expectStatus((await h.post('/egypay/webhooks/fake', paidWebhook(reference, egp(4000)))).status, 200, 'paid webhook');
      expect((await find(h, reference)).status).toBe('paid');
      expect(queue.queued).toBe(1);

      // A refund event needs an inquiry; the provider is down, so processing fails.
      h.fake.failNext(errHttp('fake', 'connection reset', false, true));
      const refund = webhook(testSecret, { event_id: 'r-down', kind: 'refund', reference, status: 'refunded' });
      await h.post('/egypay/webhooks/fake', refund);
      let receipts = await h.receipts();
      let last = receipts[receipts.length - 1]!;
      expect(last.status).toBe('failed');
      expect(last.eventKey).toBe('r-down');

      // The retry command picks it up once it's old enough.
      h.clock.advance(5 * 60_000);
      const result = await h.command('egypay:webhooks:retry --older-than 1');
      expect(result.exitCode, result.output).toBe(0);
      expect(result.output).toContain('1 retried, 1 processed');
      receipts = await h.receipts();
      last = receipts[receipts.length - 1]!;
      expect(last.status).toBe('processed');
    });
  });

  it('S-WH-007 the status route', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-007');
    await engines(null, async (h) => {
      const reference = (await h.checkout(7000)).payment.reference;
      const response = await h.get('/egypay/transactions/' + reference);
      expectStatus(response.status, 200, 'status route');
      const body = JSON.parse(response.body) as Record<string, unknown>;
      expect(body.status).toBe('pending');
      expect(body.amount).toBe('70.00');
      expect(body.link).toBe('https://fake.egypay.test/checkout/' + reference);
      expect(response.headers['cache-control']).toBe('no-store');
      expectStatus((await h.get('/egypay/transactions/pay_missing')).status, 404, 'missing payment');
    });
    await engines(configWith({ EGYPAY_STATUS_ROUTE: 'false' }), async (h) => {
      const reference = (await h.checkout(7000)).payment.reference;
      expectStatus((await h.get('/egypay/transactions/' + reference)).status, 404, 'switched off');
    });
  });

  it('S-WH-008 tenant URLs without tenancy are not found', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-008');
    await engines(null, async (h) => {
      expect(h.egypay.tenancy()).toBeNull();
      const reference = (await h.checkout(1000)).payment.reference;
      expectStatus((await h.post('/egypay/webhooks/fake/acme', paidWebhook(reference, egp(1000)))).status, 404, 'tenant URL');
      expect((await find(h, reference)).status).toBe('pending');
    });
  });

  it('S-WH-009 drivers and reconcile commands', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-009');
    await engines(null, async (h) => {
      let result = await h.command('egypay:drivers');
      expect(result.exitCode).toBe(0);
      expect(result.output).toContain('fake');
      expect(result.output).toContain('paymob');
      const reference = (await h.checkout(8000)).payment.reference;
      h.fake.setStatus(reference, 'paid');
      h.clock.advance(30 * 60_000);
      result = await h.command('egypay:reconcile');
      expect(result.exitCode, result.output).toBe(0);
      expect(result.output).toContain('1 checked, 1 changed');
      expect((await find(h, reference)).status).toBe('paid');
      result = await h.command('egypay:reconcile');
      expect(result.exitCode, result.output).toBe(0);
      expect(result.output).toContain('0 checked');
    });
  });

  it('S-CONC-006 the single callback identifies the gateway by signature', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-006');
    const config = configWith({
      EGYPAY_DRIVERS: 'backup',
      EGYPAY_BACKUP_DRIVER: 'fake',
      EGYPAY_BACKUP_SECRET: 'backup-secret',
      EGYPAY_CALLBACK_GATEWAYS: 'fake,backup',
    });
    await engines(config, async (h) => {
      h.egypay.fake('backup');
      const payments = h.payments();
      const started = await payments.checkout('backup', newCheckoutRequest(egp(17000)), h.context);
      const reference = started.payment.reference;
      const body = { reference, status: 'paid', amount_minor: 17000, currency: 'EGP' };

      // Signed with the primary's secret: it verifies as `fake`, which doesn't own the payment.
      expectStatus((await payments.handleAnyWebhook(webhook(testSecret, body), h.context)).status, 200, "fake's secret");
      expect((await find(h, reference)).status).toBe('pending');
      expectStatus((await payments.handleAnyWebhook(webhook('nobody', body), h.context)).status, 401, "nobody's secret");
      expectStatus((await payments.handleAnyWebhook(webhook('backup-secret', body), h.context)).status, 200, "backup's secret");
      expect((await find(h, reference)).status).toBe('paid');
    });
  });
});
