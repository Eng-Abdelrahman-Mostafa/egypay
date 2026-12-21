/** Port of go/scenarios_webhooks_test.go. */
import { describe, expect, it } from 'vitest';
import { type Config, fromEnv, mapEnv } from '../../src/config.js';
import { paidWebhook, testSecret, webhook } from '../../src/drivers/fake.js';
import { AmountMismatch, PaymentNeedsReview, PaymentRefunded, PaymentSucceeded, WebhookReceived, WebhookRejected } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { IncomingRequest } from '../../src/gateway/gateway.js';
import { encodeJson } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import { Egypay, noopLogger } from '../../src/manager.js';
import * as store from '../../src/store/store.js';
import { engines, env } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';

import { TIMEOUT, expectCode, expectStatus, find, mergeEnv, refundOf, routingArea, routingEnv } from './helpers.js';

describe('webhook scenarios', () => {
  it('S-WH-001 a signed webhook settles once', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-001');
    await engines(null, async (h) => {
      const reference = (await h.checkout(25000)).payment.reference;
      const hook = paidWebhook(reference, egp(25000));
      expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'first webhook');
      expect((await find(h, reference)).status).toBe('paid');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'replay');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expect(h.events.of(WebhookReceived).some((e) => e.duplicate)).toBe(true);
      const receipts = await h.receipts();
      expect(receipts.length).toBe(1);
      expect(receipts[0]!.status).toBe('processed');
      expect(receipts[0]!.attempts).toBe(1n);
      expectStatus((await h.send('GET', '/egypay/webhooks/fake', hook)).status, 200, 'GET webhook');
    });
  });

  it('S-WH-002 forged webhooks are refused', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-002');
    await engines(null, async (h) => {
      const reference = (await h.checkout(10000)).payment.reference;
      const payload: Record<string, unknown> = {
        event_id: 'evt_' + reference + '_paid',
        reference,
        transaction_id: 'txn_' + reference,
        status: 'paid',
        amount_minor: 10000,
        currency: 'EGP',
      };
      const unsigned = IncomingRequest.post(encodeJson(payload)).withHeader('content-type', 'application/json');
      expectStatus((await h.post('/egypay/webhooks/fake', unsigned)).status, 401, 'unsigned');
      expectStatus((await h.post('/egypay/webhooks/fake', webhook('another-secret', payload))).status, 401, 'other secret');
      const tampered = webhook(testSecret, payload);
      payload.amount_minor = 1;
      tampered.body = Buffer.from(encodeJson(payload), 'utf8');
      expectStatus((await h.post('/egypay/webhooks/fake', tampered)).status, 401, 'tampered');
      const valid = paidWebhook(reference, egp(10000));
      expectStatus((await h.post('/egypay/webhooks/nope', valid)).status, 404, 'unknown driver');
      expectStatus((await h.post('/egypay/webhooks/paymob', valid)).status, 401, 'unconfigured driver');

      expect((await find(h, reference)).status).toBe('pending');
      expect(await h.count(store.Receipts)).toBe(0);
      const rejected = h.events.of(WebhookRejected);
      expect(rejected.length).toBe(5);
      expect(rejected.some((r) => r.reason === 'invalid signature' && r.status === 401)).toBe(true);
      expect(h.events.count(PaymentSucceeded)).toBe(0);
    });
  });

  it('S-WH-003 amounts must match', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-003');
    await engines(null, async (h) => {
      const reference = (await h.checkout(30000)).payment.reference;
      expectStatus((await h.post('/egypay/webhooks/fake', paidWebhook(reference, egp(300)))).status, 200, 'short amount');
      expect((await find(h, reference)).status).toBe('pending');
      expect(h.events.count(AmountMismatch)).toBe(1);
      const noAmount = webhook(testSecret, { event_id: 'evt_no_amount', reference, status: 'paid' });
      expectStatus((await h.post('/egypay/webhooks/fake', noAmount)).status, 200, 'no amount');
      expect((await find(h, reference)).status).toBe('pending');
      const mismatches = h.events.of(AmountMismatch);
      expect(mismatches.length).toBe(2);
      expect(mismatches[1]!.received).toBeNull();
      const unknown = paidWebhook('pay_unknown', egp(100));
      expectStatus((await h.post('/egypay/webhooks/fake', unknown)).status, 200, 'unknown payment');
      const receipts = await h.receipts();
      expect(receipts.some((r) => r.status === 'ignored' && r.eventKey === 'evt_pay_unknown_paid')).toBe(true);
    });
  });

  it('S-WH-004 refund webhooks take the provider total', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-004');
    await engines(null, async (h) => {
      const reference = (await h.checkout(10000)).payment.reference;
      expectStatus((await h.post('/egypay/webhooks/fake', paidWebhook(reference, egp(10000)))).status, 200, 'paid');
      await h.payments().refund(reference, refundOf(3000, ''), h.context);
      const refund = webhook(testSecret, { event_id: 'r1', kind: 'refund', reference, status: 'refunded', amount_minor: 3000, currency: 'EGP' });
      expectStatus((await h.post('/egypay/webhooks/fake', refund)).status, 200, 'refund webhook');
      const p = await find(h, reference);
      expect(p.status).toBe('partially_refunded');
      expect(p.refunded.minor).toBe(3000n);
      expect(h.events.count(PaymentRefunded)).toBe(1);
    });
  });

  it('S-WH-006 the return route inquires', { timeout: TIMEOUT }, async () => {
    scenario('S-WH-006');
    await engines(null, async (h) => {
      const reference = (await h.checkout(6000)).payment.reference;
      const url = '/egypay/return/fake?reference=' + reference + '&status=paid';
      let response = await h.get(url);
      expectStatus(response.status, 303, 'pending return');
      expect(response.headers.location).toBe('/pending?reference=' + reference + '&status=pending');
      expect((await find(h, reference)).status).toBe('pending');
      expect(h.fake.inquiries().length).toBe(1);
      h.fake.setStatus(reference, 'paid');
      response = await h.get(url);
      expect(response.headers.location).toBe('/paid?reference=' + reference + '&status=paid');
      expect((await find(h, reference)).status).toBe('paid');
      const failed = (await h.checkout(6000)).payment.reference;
      h.fake.setStatus(failed, 'failed');
      expect((await h.get('/egypay/return/fake?reference=' + failed)).headers.location).toBe('/failed?reference=' + failed + '&status=failed');
      expect((await h.get('/egypay/return/fake?reference=pay_nope')).headers.location).toBe('/pending?status=unknown');
    });
  });

  it('S-ROUTE-007 a disabled gateway still settles', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-007');
    await engines(routingArea, async (h) => {
      h.egypay.fake('backup');
      const started = await h.payments().checkout('backup', newCheckoutRequest(egp(4000)), h.context);

      // The application restarts with EGYPAY_BACKUP_ENABLED=false, on the same database.
      const disabledConfig = fromEnv(mapEnv(mergeEnv(routingEnv(), { EGYPAY_BACKUP_ENABLED: 'false' })));
      h.egypay = new Egypay(disabledConfig).setDatabase(h.db).setEvents(h.events).setLogger(noopLogger);
      h.egypay.fake('backup');
      await expectCode(h.payments().checkout('backup', newCheckoutRequest(egp(4000)), h.context), 'unavailable');
      expectStatus((await h.post('/egypay/webhooks/backup', paidWebhook(started.payment.reference, egp(4000)))).status, 200, 'webhook');
      expect((await find(h, started.payment.reference)).status).toBe('paid');
    });
  });

  it('S-ROUTE-011 a payment after a failure needs review', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-011');
    await engines(routingArea, async (h) => {
      const reference = (await h.checkout(2500)).payment.reference;
      h.fake.setStatus(reference, 'expired');
      await h.payments().sync(reference, h.context);
      expectStatus((await h.post('/egypay/webhooks/fake', paidWebhook(reference, egp(2500)))).status, 200, 'webhook');
      const p = await find(h, reference);
      expect(p.status).toBe('paid');
      expect(p.needsReview).toBe(true);
      expect(h.events.count(PaymentNeedsReview)).toBe(1);
    });
  });
});
