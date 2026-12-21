/** Port of go/scenarios_concurrency_test.go. */
import { describe, expect, it } from 'vitest';
import { paidWebhook, signatureHeader, testSecret, webhook } from '../../src/drivers/fake.js';
import { PaymentStatusChanged, PaymentSucceeded, WebhookRejected } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { IncomingRequest } from '../../src/gateway/gateway.js';
import { encodeJson } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import * as store from '../../src/store/store.js';
import { codeOf, configWith, engines, fresh, type Harness } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus, find, paidPayment, paidTransitions, parallel, refundOf, statusChangedRows } from './helpers.js';

function distinctPaidWebhook(reference: string, minor: number, event: string): IncomingRequest {
  return webhook(testSecret, {
    event_id: event,
    reference,
    transaction_id: 'txn_' + reference,
    status: 'paid',
    amount_minor: minor,
    currency: 'EGP',
  });
}

/** S-DB-001's flow on one engine. */
async function databaseFlow(h: Harness): Promise<void> {
  const request = () => {
    const r = newCheckoutRequest(egp(12000));
    r.idempotency_key = 'pg-1';
    return r;
  };
  const first = await h.payments().checkout('', request(), h.context);
  const second = await h.payments().checkout('', request(), h.context);
  expect(second.replayed).toBe(true);
  expect(second.payment.reference).toBe(first.payment.reference);
  const reference = first.payment.reference;
  const hook = paidWebhook(reference, egp(12000));
  expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'webhook');
  expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'webhook again');
  expect((await find(h, reference)).status).toBe('paid');
  await h.payments().refund(reference, refundOf(10000, ''), h.context);
  await expectCode(h.payments().refund(reference, refundOf(2001, ''), h.context), 'refund_exceeds_paid');
  const p = await find(h, reference);
  expect(p.status).toBe('partially_refunded');
  expect(p.refunded.minor).toBe(10000n);
  expect((await h.payments().history(reference, h.context)).length).toBe(3);
  h.clock.advance(30 * 60_000);
  const late = (await h.checkout(500)).payment.reference;
  h.fake.setStatus(late, 'expired');
  h.clock.advance(30 * 60_000);
  const report = await h.payments().reconcile(15 * 60_000, 10, h.context);
  expect(report.checked).toBe(1);
  expect(report.changed).toBe(1);
}

describe('concurrency scenarios', () => {
  it('S-CONC-001 identical webhooks settle once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-001');
    await engines(null, async (h) => {
      const payment = (await h.checkout(12000)).payment;
      const hook = paidWebhook(payment.reference, egp(12000));
      const codes: number[] = new Array(12).fill(0);
      await parallel(12, async (i) => {
        codes[i] = (await h.post('/egypay/webhooks/fake', hook)).status;
      });
      codes.forEach((code, i) => expect(code, `delivery ${i}`).toBe(200));
      expect((await find(h, payment.reference)).status).toBe('paid');
      expect(await paidTransitions(h, payment.id)).toBe(1);
      expect(await statusChangedRows(h, payment.id)).toBe(1);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expect(await h.count(store.Receipts)).toBe(1);
    });
  });

  it('S-CONC-002 distinct events and an inquiry settle once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-002');
    await engines(null, async (h) => {
      const payment = (await h.checkout(13000)).payment;
      h.fake.setStatus(payment.reference, 'paid');
      const codes: number[] = new Array(12).fill(0);
      let syncError: unknown = null;
      await parallel(13, async (i) => {
        if (i === 12) {
          try {
            await h.payments().sync(payment.reference, h.context);
          } catch (error) {
            syncError = error;
          }
          return;
        }
        codes[i] = (await h.post('/egypay/webhooks/fake', distinctPaidWebhook(payment.reference, 13000, `evt_${i}`))).status;
      });
      expect(syncError).toBeNull();
      codes.forEach((code, i) => expect(code, `delivery ${i}`).toBe(200));
      expect((await find(h, payment.reference)).status).toBe('paid');
      expect(await paidTransitions(h, payment.id)).toBe(1);
      expect(await statusChangedRows(h, payment.id)).toBe(1);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
    });
  });

  it('S-CONC-003 out-of-order webhooks never go backwards', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-003');
    await engines(null, async (h) => {
      const reference = (await h.checkout(14000)).payment.reference;
      const statuses = ['paid', 'pending', 'failed'];
      for (let i = 0; i < statuses.length; i++) {
        const hook = webhook(testSecret, { event_id: `evt_order_${i}`, reference, status: statuses[i], amount_minor: 14000, currency: 'EGP' });
        expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, statuses[i]!);
      }
      expect((await find(h, reference)).status).toBe('paid');
      expect(h.events.count(PaymentStatusChanged)).toBe(1);
    });
  });

  it('S-CONC-004 forged webhooks are never stored', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-004');
    await engines(null, async (h) => {
      const reference = (await h.checkout(15000)).payment.reference;
      const payload = { event_id: 'evt_forged', reference, status: 'paid', amount_minor: 15000, currency: 'EGP' };
      const other = { event_id: 'evt_other', reference: 'pay_other', status: 'paid', amount_minor: 1, currency: 'EGP' };
      const body = encodeJson(payload);
      const foreign = webhook(testSecret, other);
      const borrowed = IncomingRequest.post(body)
        .withHeader('content-type', 'application/json')
        .withHeader(signatureHeader, foreign.header(signatureHeader) ?? '');
      const requests = [
        webhook('another-secret', payload),
        borrowed,
        IncomingRequest.post(body).withHeader('content-type', 'application/json'),
        IncomingRequest.post(body).withHeader(signatureHeader, 'zz'),
      ];
      for (let i = 0; i < requests.length; i++) {
        expectStatus((await h.post('/egypay/webhooks/fake', requests[i]!)).status, 401, `forgery ${i}`);
      }
      expect(await h.count(store.Receipts)).toBe(0);
      expect((await find(h, reference)).status).toBe('pending');
      expect(h.events.count(WebhookRejected)).toBe(4);
      expect(h.events.count(PaymentSucceeded)).toBe(0);
    });
  });

  it("S-CONC-005 a webhook for another gateway's payment is ignored", { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-005');
    const config = configWith({ EGYPAY_DRIVERS: 'backup', EGYPAY_BACKUP_DRIVER: 'fake', EGYPAY_BACKUP_SECRET: testSecret });
    await engines(config, async (h) => {
      const reference = (await h.checkout(16000)).payment.reference;
      expectStatus((await h.post('/egypay/webhooks/backup', paidWebhook(reference, egp(16000)))).status, 200, 'backup');
      expect((await find(h, reference)).status).toBe('pending');
    });
  });

  it('S-CONC-007 parallel webhooks and inquiries settle once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-007');
    await engines(null, async (h) => {
      const payment = (await h.checkout(50000)).payment;
      h.fake.setStatus(payment.reference, 'paid');
      const identical = paidWebhook(payment.reference, egp(50000));
      const failures: string[] = new Array(16).fill('');
      await parallel(16, async (i) => {
        switch (i % 3) {
          case 0: {
            const code = (await h.post('/egypay/webhooks/fake', identical)).status;
            if (code !== 200) failures[i] = `identical webhook answered ${code}`;
            break;
          }
          case 1: {
            const code = (await h.post('/egypay/webhooks/fake', distinctPaidWebhook(payment.reference, 50000, `evt_race_${i}`))).status;
            if (code !== 200) failures[i] = `distinct webhook answered ${code}`;
            break;
          }
          default:
            try {
              await h.payments().sync(payment.reference, h.context);
            } catch (error) {
              failures[i] = 'inquiry: ' + String(error);
            }
        }
      });
      for (const f of failures) expect(f).toBe('');
      expect((await find(h, payment.reference)).status).toBe('paid');
      expect(await paidTransitions(h, payment.id)).toBe(1);
      expect(await statusChangedRows(h, payment.id)).toBe(1);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
    });
  });

  it('S-CONC-008 parallel refunds never exceed the payment', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-008');
    await engines(null, async (h) => {
      const payment = await paidPayment(h, 10000);
      const errors: unknown[] = new Array(16).fill(null);
      await parallel(16, async (i) => {
        try {
          await h.payments().refund(payment.reference, refundOf(3000, `race-${i}`), h.context);
        } catch (error) {
          errors[i] = error;
        }
      });
      let succeeded = 0;
      for (const error of errors) {
        if (error === null) succeeded++;
        else expect(codeOf(error), String(error)).toBe('refund_exceeds_paid');
      }
      const p = await find(h, payment.reference);
      expect(succeeded).toBe(3);
      expect(p.refunded.minor).toBe(9000n);
      expect(p.status).toBe('partially_refunded');
    });
  });

  it('S-DB-001 PostgreSQL', { timeout: TIMEOUT }, async (ctx) => {
    scenario('S-DB-001');
    const h = await fresh('postgres');
    if (h === null) return ctx.skip();
    try {
      await databaseFlow(h);
    } finally {
      await h.close();
    }
  });

  it('S-DB-002 MySQL', { timeout: TIMEOUT }, async (ctx) => {
    scenario('S-DB-002');
    const h = await fresh('mysql');
    if (h === null) return ctx.skip();
    try {
      await databaseFlow(h);
    } finally {
      await h.close();
    }
  });
});
