/** Port of go/scenarios_payments_test.go. */
import { describe, expect, it } from 'vitest';
import { AmountMismatch, PaymentRefunded, PaymentStatusChanged, PaymentSucceeded } from '../../src/events.js';
import { actionLink, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { EgypayError, errProvider, errTimedOut } from '../../src/gateway/errors.js';
import { newRefundRequest, type RefundRequest } from '../../src/gateway/gateway.js';
import { JsonNumber } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import * as store from '../../src/store/store.js';
import type { PaymentTransaction } from '../../src/store/store.js';
import { code, engines, type Harness, rejection } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';

import { TIMEOUT, expectCode, find, paidPayment, refundOf } from './helpers.js';

describe('payments scenarios', () => {
  it('S-PAY-001 checkout stores a pending payment', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-001');
    await engines(null, async (h) => {
      const request = newCheckoutRequest(egp(15000));
      request.description = 'Course';
      request.metadata = { order_id: new JsonNumber('42') };
      const started = await h.payments().checkout('fake', request, h.context);
      expect(started.replayed).toBe(false);
      const payment = started.payment;
      expect(payment.status).toBe('pending');
      expect(payment.reference.startsWith('pay_')).toBe(true);
      expect(payment.providerReference).toBe('fake_' + payment.reference);
      const orderId = payment.metadata?.order_id;
      expect(orderId).toBeInstanceOf(JsonNumber);
      expect((orderId as JsonNumber).text).toBe('42');
      expect(started.frontend().link).toBe('https://fake.egypay.test/checkout/' + payment.reference);
      const sent = h.fake.checkouts();
      expect(sent.length).toBe(1);
      expect(sent[0]!.webhook_url).toBe('https://shop.test/egypay/webhooks/fake');
      expect(sent[0]!.return_url).toBe('https://shop.test/egypay/return/fake');
      const found = await find(h, payment.reference);
      expect(found.amount).toEqual(egp(15000));
      const history = await h.payments().history(payment.reference, h.context);
      expect(history.length).toBe(1);
      expect(history[0]!.toStatus).toBe('pending');
      expect(history[0]!.source).toBe('checkout');
      await expectCode(h.payments().findOrFail('pay_missing', h.context), 'not_found');
    });
  });

  it('S-PAY-002 idempotency keys', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-002');
    await engines(null, async (h) => {
      const checkout = (minor: number, key: string) => {
        const request = newCheckoutRequest(egp(minor));
        request.idempotency_key = key;
        return h.payments().checkout('', request, h.context);
      };
      const first = await checkout(9900, 'order-1');
      const second = await checkout(9900, 'order-1');
      expect(second.replayed).toBe(true);
      expect(second.payment.reference).toBe(first.payment.reference);
      expect(actionLink(first.checkout.action)).toBe(actionLink(second.checkout.action));
      expect(h.fake.checkouts().length).toBe(1);
      const conflict = await rejection(checkout(10000, 'order-1'));
      expect(conflict).toBeInstanceOf(EgypayError);
      expect((conflict as EgypayError).code).toBe('idempotency_conflict');
      expect((conflict as EgypayError).detail).toBe('order-1');

      h.fake.failNext(errProvider('fake', 422, 'refused', 'refused'));
      await expectCode(checkout(1000, 'order-2'), 'provider');
      const rows = await store.findByIdempotencyKey(h.egypay.bind(h.context), '', 'order-2');
      expect(rows?.status).toBe('failed');
      const retried = await checkout(1000, 'order-2');
      expect(retried.replayed).toBe(false);
      expect(retried.payment.status).toBe('pending');

      h.fake.failNext(errProvider('fake', 502, '', 'bad gateway'));
      await expectCode(checkout(1000, 'order-3'), 'provider');
      const row = await store.findByIdempotencyKey(h.egypay.bind(h.context), '', 'order-3');
      expect(row?.status).toBe('pending');
      const calls = h.fake.checkouts().length;
      await expectCode(checkout(1000, 'order-3'), 'invalid_state');
      expect(h.fake.checkouts().length).toBe(calls);

      const again = newCheckoutRequest(egp(500));
      again.reference = first.payment.reference;
      await expectCode(h.payments().checkout('', again, h.context), 'invalid_request');
    });
  });

  it('S-PAY-003 inquiries settle and never go backwards', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-003');
    await engines(null, async (h) => {
      const started = await h.checkout(5000);
      const reference = started.payment.reference;
      h.fake.setStatus(reference, 'paid');
      let payment = await h.payments().sync(reference, h.context);
      expect(payment?.status).toBe('paid');
      expect(payment?.paidAt).not.toBeNull();
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      const changes = h.events.of(PaymentStatusChanged);
      expect(changes.length).toBe(1);
      expect(changes[0]!.from).toBe('pending');
      expect(changes[0]!.to).toBe('paid');
      h.fake.setStatus(reference, 'failed');
      payment = await h.payments().sync(reference, h.context);
      expect(payment?.status).toBe('paid');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expect((await h.payments().history(reference, h.context)).length).toBe(2);
    });
  });

  it('S-PAY-004 a different amount is never settled', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-004');
    await engines(null, async (h) => {
      const started = await h.checkout(50000);
      const reference = started.payment.reference;
      h.fake.setStatus(reference, 'paid');
      h.fake.setAmount(reference, egp(100));
      const payment = await h.payments().sync(reference, h.context);
      expect(payment?.status).toBe('pending');
      expect(payment?.lastError ?? '').toContain('amount mismatch');
      const mismatches = h.events.of(AmountMismatch);
      expect(mismatches.length).toBe(1);
      expect(mismatches[0]!.expected).toEqual(egp(50000));
      expect(mismatches[0]!.received).toEqual(egp(100));
      expect(h.events.count(PaymentSucceeded)).toBe(0);
      const history = await h.payments().history(reference, h.context);
      expect(history[history.length - 1]!.note ?? '').toContain('amount mismatch');
    });
  });

  it('S-PAY-005 refunds', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-005');
    await engines(null, async (h) => {
      let payment = await paidPayment(h, 10000);
      const reference = payment.reference;
      const payments = h.payments();
      const refund = await payments.refund(reference, refundOf(3000, 'r-1'), h.context);
      expect(refund.status).toBe('succeeded');
      payment = await find(h, reference);
      expect(payment.status).toBe('partially_refunded');
      expect(payment.refunded.minor).toBe(3000n);
      expect(h.fake.refunds().length).toBe(1);
      expect(h.fake.refunds()[0]!.amount.minor).toBe(3000n);
      const again = await payments.refund(reference, refundOf(3000, 'r-1'), h.context);
      expect(again.id).toBe(refund.id);
      expect(h.fake.refunds().length).toBe(1);
      await expectCode(payments.refund(reference, refundOf(3100, 'r-1'), h.context), 'idempotency_conflict');
      await expectCode(payments.refund(reference, refundOf(7001, ''), h.context), 'refund_exceeds_paid');
      await expectCode(payments.refund(reference, newRefundRequest({ minor: 100n, currency: 'USD' }), h.context), 'invalid_request');

      await payments.refund(reference, refundOf(2000, ''), h.context);
      payment = await find(h, reference);
      expect(payment.status).toBe('partially_refunded');
      expect(payment.refunded.minor).toBe(5000n);
      await payments.refund(reference, refundOf(5000, ''), h.context);
      payment = await find(h, reference);
      expect(payment.status).toBe('refunded');
      expect(store.refundable(payment).minor).toBe(0n);
      expect((await payments.refunds(reference, h.context)).length).toBe(3);
      expect(h.events.count(PaymentRefunded)).toBe(3);
      await expectCode(payments.refund(reference, refundOf(1, ''), h.context), 'invalid_state');
    });
  });

  it('S-PAY-006 a refused refund releases the reservation', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-006');
    await engines(null, async (h) => {
      const payment = await paidPayment(h, 10000);
      h.fake.failNext(errProvider('fake', 400, 'refund_rejected', 'rejected'));
      await expectCode(h.payments().refund(payment.reference, refundOf(10000, ''), h.context), 'provider');
      const refunds = await h.payments().refunds(payment.reference, h.context);
      expect(refunds.length).toBe(1);
      expect(refunds[0]!.status).toBe('failed');
      await h.payments().refund(payment.reference, refundOf(10000, ''), h.context);
      expect((await find(h, payment.reference)).status).toBe('refunded');
    });
  });

  it('S-PAY-007 status machine operations', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-007');
    await engines(null, async (h) => {
      const payments = h.payments();
      const pending = (await h.checkout(1000)).payment.reference;
      await expectCode(payments.void(pending, h.context), 'invalid_state');
      await expectCode(payments.capture(pending, null, h.context), 'invalid_state');
      const cancelled = await payments.cancel(pending, h.context);
      expect(cancelled.status).toBe('cancelled');
      expect(cancelled.cancelledAt).not.toBeNull();

      const authorized = (await h.checkout(2000)).payment.reference;
      h.fake.setStatus(authorized, 'authorized');
      await payments.sync(authorized, h.context);
      const captured = await payments.capture(authorized, null, h.context);
      expect(captured.status).toBe('paid');
      const voided = await payments.void(authorized, h.context);
      expect(voided.status).toBe('voided');
      expect(h.fake.voids()).toEqual([authorized]);

      const manual = (await h.checkout(3000)).payment.reference;
      const marked = await payments.mark(manual, 'paid', 'paid at the branch', h.context);
      expect(marked.status).toBe('paid');
      const history = await payments.history(manual, h.context);
      const last = history[history.length - 1]!;
      expect(last.note).toBe('paid at the branch');
      expect(last.source).toBe('manual');
      await expectCode(payments.mark(manual, 'pending', 'back', h.context), 'invalid_state');
    });
  });

  it('S-PAY-008 reconcile stale open payments', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-008');
    await engines(null, async (h) => {
      const first = (await h.checkout(1000)).payment.reference;
      const second = (await h.checkout(2000)).payment.reference;
      h.fake.setStatus(first, 'paid');
      h.fake.setStatus(second, 'expired');
      let report = await h.payments().reconcile(15 * 60_000, 100, h.context);
      expect(report.checked).toBe(0);
      h.clock.advance(20 * 60_000);
      report = await h.payments().reconcile(15 * 60_000, 100, h.context);
      expect(report.checked).toBe(2);
      expect(report.changed).toBe(2);
      expect((await find(h, first)).status).toBe('paid');
      expect((await find(h, second)).status).toBe('expired');
    });
  });

  it('S-PAY-009 an ambiguous refund keeps the reservation', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-009');
    await engines(null, async (h) => {
      const payment = await paidPayment(h, 10000);
      h.fake.failNext(errTimedOut('fake'));
      await expectCode(h.payments().refund(payment.reference, refundOf(10000, 'r-timeout'), h.context), 'http');
      const refunds = await h.payments().refunds(payment.reference, h.context);
      expect(refunds.length).toBe(1);
      expect(refunds[0]!.status).toBe('pending');
      await expectCode(h.payments().refund(payment.reference, refundOf(100, ''), h.context), 'refund_exceeds_paid');
      const refund = await h.payments().completeRefund('r-timeout', 'succeeded', null, h.context);
      expect(refund.status).toBe('succeeded');
      expect((await find(h, payment.reference)).status).toBe('refunded');
    });
  });

  it('S-PAY-010 a refund is counted once', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-010');
    await engines(null, async (h) => {
      const payment = await paidPayment(h, 10000);
      h.fake.failNext(errTimedOut('fake'));
      await expectCode(h.payments().refund(payment.reference, refundOf(3000, 'r-late'), h.context), 'http');
      // The provider did refund it.
      h.fake.recordRefund(payment.reference, egp(3000));
      const synced = await h.payments().sync(payment.reference, h.context);
      expect(synced?.status).toBe('partially_refunded');
      expect(synced?.refunded.minor).toBe(3000n);
      await h.payments().completeRefund('r-late', 'succeeded', null, h.context);
      const p = await find(h, payment.reference);
      expect(p.status).toBe('partially_refunded');
      expect(p.refunded.minor).toBe(3000n);
    });
  });

  it('S-PAY-011 no provider calls inside transactions', { timeout: TIMEOUT }, async () => {
    scenario('S-PAY-011');
    await engines(null, async (h) => {
      const ctx = h.egypay.bind(h.context);
      await expectCode(
        store.transaction(ctx, () => h.payments().checkout('fake', newCheckoutRequest(egp(10000)), ctx)),
        'framework',
      );
      expect(h.fake.checkouts().length).toBe(0);
      await h.checkout(10000);
      expect(h.fake.checkouts().length).toBe(1);
    });
  });

  it("events wait for the caller's transaction", { timeout: TIMEOUT }, async () => {
    await engines(null, async (h) => {
      const rolledBack = (await h.checkout(1000)).payment.reference;
      const ctx = h.egypay.bind(h.context);
      let early = false;
      const error = await rejection(
        store.transaction(ctx, async () => {
          await h.payments().mark(rolledBack, 'paid', 'at the branch', ctx);
          if (h.events.count(PaymentSucceeded) !== 0) early = true;
          throw new Error('roll back');
        }),
      );
      expect(early).toBe(false);
      expect(error).toBeTruthy();
      expect(h.events.count(PaymentSucceeded)).toBe(0);
      expect((await find(h, rolledBack)).status).toBe('pending');
      const committed = (await h.checkout(1000)).payment.reference;
      await store.transaction(ctx, async () => {
        await h.payments().mark(committed, 'paid', 'at the branch', ctx);
      });
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      const rows = await h.outboxRows();
      expect(rows.length).toBe(1);
      expect(rows[0]!.status).toBe('delivered');
    });
  });
});
