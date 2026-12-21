/** Port of go/scenarios_routing_test.go (S-ROUTE-007 lives in webhooks.test.ts). */
import { describe, expect, it } from 'vitest';
import { type Config, fromEnv, mapEnv } from '../../src/config.js';
import { type FakeGateway, paidWebhook } from '../../src/drivers/fake.js';
import { PaymentNeedsReview, PaymentSucceeded } from '../../src/events.js';
import { fixed, newSchedule, percentBps } from '../../src/fees/index.js';
import { type CheckoutRequest, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { EgypayError, errConnectionRefused, errProvider, errTimedOut } from '../../src/gateway/errors.js';
import { card } from '../../src/gateway/method.js';
import { egp } from '../../src/gateway/money.js';
import { type GatewayOption, newSelection } from '../../src/intents.js';
import { newRoute } from '../../src/routing/routing.js';
import { engines, type Harness, rejection } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus, find, mergeEnv, routingArea, routingEnv } from './helpers.js';

/** The routing area setup with extra variables. */
function routingWith(extra: Record<string, string>): () => Config {
  return () => fromEnv(mapEnv(mergeEnv(routingEnv(), extra)));
}

/** The area's three gateways' provider sides. */
function routingFakes(h: Harness): [FakeGateway, FakeGateway, FakeGateway] {
  h.fake = h.egypay.fake('fake');
  return [h.fake, h.egypay.fake('backup'), h.egypay.fake('spare')];
}

function egpOrder(minor: number): CheckoutRequest {
  return newCheckoutRequest(egp(minor));
}

function keyed(request: CheckoutRequest, key: string): CheckoutRequest {
  request.idempotency_key = key;
  return request;
}

function checkouts(g: FakeGateway, want: number, what: string): void {
  expect(g.checkouts().length, `${what}: checkout calls`).toBe(want);
}

describe('routing scenarios', () => {
  it('S-ROUTE-001 the primary takes the payment', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-001');
    await engines(routingArea, async (h) => {
      const [primary, backup] = routingFakes(h);
      const started = await h.payments().checkoutRouted(egpOrder(10000), null, h.context);
      expect(started.payment.provider).toBe('fake');
      expect(started.skipped.length).toBe(0);
      expect(started.intent).not.toBeNull();
      checkouts(primary, 1, 'fake');
      checkouts(backup, 0, 'backup');
    });
  });

  it('S-ROUTE-002 a refused connection fails over', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-002');
    await engines(routingArea, async (h) => {
      const [primary, backup, spare] = routingFakes(h);
      primary.failCheckouts(errConnectionRefused('fake'));
      const payments = h.payments();
      const started = await payments.checkoutRouted(egpOrder(10000), null, h.context);
      expect(started.payment.provider).toBe('backup');
      expect(started.skipped.length).toBe(1);
      expect(started.skipped[0].gateway).toBe('fake');
      expect(started.skipped[0].reference).not.toBeNull();
      // The refused attempt is stored as failed: the provider never saw it.
      expect((await find(h, started.skipped[0].reference!)).status, 'refused attempt').toBe('failed');
      checkouts(backup, 1, 'backup');
      checkouts(spare, 0, 'spare');
      const attempts = await payments.attempts(started.intent!.reference, h.context);
      expect(attempts.length).toBe(2);
    });
  });

  it('S-ROUTE-003 only certain refusals fail over', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-003');
    await engines(routingArea, async (h) => {
      const [primary, backup] = routingFakes(h);
      const payments = h.payments();

      // A 4xx refusal proves the provider holds nothing.
      primary.failCheckouts(errProvider('fake', 422, '', 'merchant disabled'));
      const started = await payments.checkoutRouted(egpOrder(5000), null, h.context);
      expect(started.payment.provider).toBe('backup');

      // A timeout may hide a payment the provider created: routing stops.
      primary.failCheckouts(errTimedOut('fake'));
      const error = await rejection(payments.checkoutRouted(egpOrder(6000), null, h.context));
      expect(error).toBeInstanceOf(EgypayError);
      expect((error as EgypayError).code).toBe('http');
      expect((error as EgypayError).timeout, 'expected a timeout').toBe(true);
      checkouts(backup, 1, 'backup after a timeout');

      // So does a server error.
      primary.failCheckouts(errProvider('fake', 503, '', 'unavailable'));
      await expectCode(payments.checkoutRouted(egpOrder(7000), null, h.context), 'provider');
      checkouts(backup, 1, 'backup after a 503');
    });
  });

  it('S-ROUTE-004 a retry after an unknown outcome', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-004');
    await engines(routingArea, async (h) => {
      const [primary, backup] = routingFakes(h);
      primary.failCheckouts(errTimedOut('fake'));
      const payments = h.payments();
      const request = () => keyed(egpOrder(8000), 'order-80');
      expect(await rejection(payments.checkoutRouted(request(), null, h.context)), 'the timed-out checkout succeeded').toBeTruthy();
      primary.clearCheckoutFailures();

      // Same key again: the first attempt may still be paid at the provider.
      await expectCode(payments.checkoutRouted(request(), null, h.context), 'invalid_state');
      checkouts(backup, 0, 'backup');
      checkouts(primary, 0, 'fake');

      // Once reconciliation learns the provider never took it, a new attempt may start.
      const intent = await payments.createIntent(request(), h.context);
      const attempts = await payments.attempts(intent.reference, h.context);
      const stuck = attempts[0].reference;
      primary.setStatus(stuck, 'failed');
      await payments.sync(stuck, h.context);
      const retried = await payments.checkoutRouted(request(), null, h.context);
      expect(retried.replayed).toBe(false);
      expect(retried.payment.provider).toBe('fake');
    });
  });

  it('S-ROUTE-005 a repeated routed checkout returns the open attempt', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-005');
    await engines(routingArea, async (h) => {
      const [primary] = routingFakes(h);
      const payments = h.payments();
      const first = await payments.checkoutRouted(keyed(egpOrder(9000), 'order-90'), null, h.context);
      const again = await payments.checkoutRouted(keyed(egpOrder(9000), 'order-90'), null, h.context);
      expect(again.replayed).toBe(true);
      expect(again.payment.reference).toBe(first.payment.reference);
      checkouts(primary, 1, 'fake');
      await expectCode(payments.checkoutRouted(keyed(egpOrder(9100), 'order-90'), null, h.context), 'idempotency_conflict');
    });
  });

  it('S-ROUTE-006 unavailable gateways are skipped', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-006');
    await engines(routingWith({ EGYPAY_FAKE_ENABLED: 'false', EGYPAY_BACKUP_MAX_MINOR: '10000' }), async (h) => {
      const [primary, backup, spare] = routingFakes(h);
      const payments = h.payments();
      let started = await payments.checkoutRouted(egpOrder(15000), null, h.context);
      expect(started.payment.provider).toBe('spare');
      expect(started.skipped.map((s) => s.gateway)).toEqual(['fake', 'backup']);
      checkouts(primary, 0, 'fake');
      checkouts(backup, 0, 'backup');
      checkouts(spare, 1, 'spare');

      await expectCode(payments.checkout('fake', egpOrder(1000), h.context), 'unavailable');

      // An explicit route wins over the configured one.
      started = await payments.checkoutRouted(egpOrder(2000), newRoute('backup'), h.context);
      expect(started.payment.provider, 'explicit route').toBe('backup');
    });
  });

  it('S-ROUTE-008 the circuit opens and routing moves on', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-008');
    await engines(routingWith({ EGYPAY_CIRCUIT_THRESHOLD: '2' }), async (h) => {
      const [primary, backup] = routingFakes(h);
      primary.failCheckouts(errConnectionRefused('fake'));
      const payments = h.payments();
      for (let i = 0; i < 2; i++) {
        const started = await payments.checkoutRouted(egpOrder(1000), null, h.context);
        expect(started.skipped.length, `checkout ${i + 1}`).toBeGreaterThan(0);
        expect(started.skipped[0].reference, `checkout ${i + 1}`).not.toBeNull();
      }
      // Open: the primary isn't tried at all now (no attempt is stored for it).
      const started = await payments.checkoutRouted(egpOrder(1000), null, h.context);
      expect(started.payment.provider).toBe('backup');
      expect(started.skipped[0].reason).toContain('circuit');
      expect(started.skipped[0].reference).toBeNull();
      checkouts(backup, 3, 'backup');
    });
  });

  it('S-ROUTE-009 the picker lists gateways and methods', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-009');
    await engines(routingWith({ EGYPAY_SPARE_ENABLED: 'false' }), async (h) => {
      routingFakes(h);
      h.egypay.setFees(
        newSchedule()
          .surcharge(fixed(500n).forProvider('backup').forMethod('card'))
          .gateway(percentBps(200).named('card processing')),
      );
      const payments = h.payments();
      const intent = await payments.createIntent(egpOrder(20000), h.context);
      const options = await payments.options(intent.reference, h.context);
      let cardOption: GatewayOption | undefined;
      let spare: GatewayOption | undefined;
      for (const o of options) {
        if (o.gateway === 'backup' && o.method === 'card') cardOption = o;
        if (o.gateway === 'spare' && spare === undefined) spare = o;
        expect(o.gateway === 'paymob' || o.gateway === 'kashier', `unconfigured gateway ${o.gateway} listed`).toBe(false);
      }
      expect(cardOption).toBeDefined();
      expect(cardOption!.available).toBe(true);
      expect(cardOption!.label).toBe('Backup cards');
      expect(cardOption!.logo).toBe('backup');
      expect(cardOption!.surcharge).toEqual(egp(500));
      expect(cardOption!.total).toEqual(egp(20500));
      expect(cardOption!.fees.rules).toEqual(['card processing']);
      expect(spare).toBeDefined();
      expect(spare!.available).toBe(false);
      expect(spare!.reason).toContain('disabled');

      const choice = newSelection('backup').withMethod(card);
      const started = await payments.execute(intent.reference, choice, h.context);
      expect(started.payment.provider).toBe('backup');
      expect(started.payment.amount).toEqual(egp(20500));
      const again = await payments.execute(intent.reference, choice, h.context);
      expect(again.replayed).toBe(true);
      expect(again.payment.reference).toBe(started.payment.reference);
    });
  });

  it('S-ROUTE-010 a second paid attempt is flagged', { timeout: TIMEOUT }, async () => {
    scenario('S-ROUTE-010');
    await engines(routingArea, async (h) => {
      routingFakes(h);
      const payments = h.payments();
      const intent = await payments.createIntent(egpOrder(30000), h.context);
      const first = await payments.execute(intent.reference, newSelection('fake'), h.context);
      const second = await payments.execute(intent.reference, newSelection('backup'), h.context);
      for (const attempt of [first, second]) {
        const webhook = paidWebhook(attempt.payment.reference, egp(30000));
        expectStatus((await h.post('/egypay/webhooks/' + attempt.payment.provider, webhook)).status, 200, attempt.payment.provider);
      }
      const paid = await payments.intent(intent.reference, h.context);
      expect(paid!.status).toBe('paid');
      expect(paid!.paidTransactionId).toBe(first.payment.id);
      const p = await find(h, second.payment.reference);
      expect(p.status).toBe('paid');
      expect(p.needsReview).toBe(true);
      expect(h.events.count(PaymentSucceeded)).toBe(2);
      expect(h.events.count(PaymentNeedsReview)).toBe(1);
      await expectCode(payments.execute(intent.reference, newSelection('spare'), h.context), 'invalid_state');
    });
  });
});
