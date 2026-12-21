/** Port of go/scenarios_race_ext_test.go. */
import { describe, expect, it } from 'vitest';
import { PaymentSucceeded } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { withTransport } from '../../src/gateway/ctx.js';
import type { IncomingRequest } from '../../src/gateway/gateway.js';
import { egp } from '../../src/gateway/money.js';
import * as store from '../../src/store/store.js';
import type { PaymentTransaction } from '../../src/store/store.js';
import { configWith, engines, type Harness } from '../../src/testing/egypaytest.js';
import { fakeProvider, fixture, type Provider, signedWebhook, testConfig, testEnv } from '../../src/testing/providers.js';
import { scenario } from '../conformance/report.js';
import {
  TIMEOUT,
  expectCode,
  expectStatus,
  find,
  paidTransitions,
  parallel,
  pipelineReference,
  providerWith,
  refundOf,
  statusChangedRows,
} from './helpers.js';

const raceTasks = 16;

/**
 * Deliver request to driver raceTasks times at once, one task in four running an inquiry instead;
 * every delivery must answer 200.
 */
async function raceWebhooks(h: Harness, driver: string, request: IncomingRequest, reference: string): Promise<void> {
  const statuses: number[] = new Array(raceTasks).fill(0);
  await parallel(raceTasks, async (i) => {
    if (i % 4 === 3) {
      // An inquiry racing the webhooks may fail on a transient lock; the webhooks must still
      // settle exactly once.
      try {
        await h.payments().sync(reference, h.context);
      } catch {
        // ignored
      }
      statuses[i] = 200;
      return;
    }
    statuses[i] = (await h.payments().handleWebhook(driver, request, h.context)).status;
  });
  statuses.forEach((status, i) => expect(status, `${driver}: delivery ${i} (all: ${statuses.join(',')})`).toBe(200));
}

/** Check reference is paid with one transition to paid and one status_changed row. */
async function paidOnce(h: Harness, reference: string): Promise<PaymentTransaction> {
  const payment = await find(h, reference);
  expect(payment.status).toBe('paid');
  expect(await paidTransitions(h, payment.id)).toBe(1);
  expect(await statusChangedRows(h, payment.id)).toBe(1);
  return payment;
}

function myFatoorahHarnesses(fn: (h: Harness) => Promise<void>): Promise<void> {
  return engines(configWith(testEnv('myfatoorah')), fn);
}

/** MyFatoorah's API from its fixtures, with the refund-status endpoint answering refundStatus. */
function myFatoorahRefundStatus(refundStatus: string): Provider {
  return providerWith('myfatoorah', [['*/v2/GetRefundStatus', refundStatus]], null);
}

describe('race scenarios (extended)', () => {
  it('S-CONC-010 parallel MyFatoorah webhooks settle once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-010');
    await myFatoorahHarnesses(async (h) => {
      h.context = withTransport(h.context, fakeProvider('myfatoorah'));
      const request = newCheckoutRequest(egp(10000));
      request.reference = pipelineReference;
      const reference = (await h.payments().checkout('myfatoorah', request, h.context)).payment.reference;
      const webhook = signedWebhook(testConfig('myfatoorah'), fixture('myfatoorah/webhook_paid.json'));
      await raceWebhooks(h, 'myfatoorah', webhook, reference);
      await paidOnce(h, reference);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
    });
  });

  it('S-CONC-012 parallel MyFatoorah refund webhooks count once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-012');
    await myFatoorahHarnesses(async (h) => {
      const base = h.context;
      const config = testConfig('myfatoorah');
      h.context = withTransport(base, myFatoorahRefundStatus('{"IsSuccess": true, "Data": {"RefundStatusResult": []}}'));
      const request = newCheckoutRequest(egp(10000));
      request.reference = pipelineReference;
      await h.payments().checkout('myfatoorah', request, h.context);
      const paid = signedWebhook(config, fixture('myfatoorah/webhook_paid.json'));
      expectStatus((await h.payments().handleWebhook('myfatoorah', paid, h.context)).status, 200, 'paid webhook');
      // MyFatoorah takes the refund for review.
      const refund = await h.payments().refund(pipelineReference, refundOf(2500, 'rf_mf'), h.context);
      expect(refund.status).toBe('pending');

      // Approved: the signed refund webhook, delivered many times at once, and the refund status
      // now listing it.
      h.context = withTransport(
        base,
        myFatoorahRefundStatus(`{"IsSuccess": true, "Data": {"RefundStatusResult": [
			{"RefundId": 309963, "RefundStatus": "Refunded", "RefundAmount": 25, "BaseCurrency": "EGP"}]}}`),
      );
      const webhook = signedWebhook(config, fixture('myfatoorah/webhook_refund.json'));
      await raceWebhooks(h, 'myfatoorah', webhook, pipelineReference);
      let payment = await find(h, pipelineReference);
      expect(payment.status).toBe('partially_refunded');
      expect(payment.refunded.minor).toBe(2500n);
      const row = await h.db
        .table(store.Events)
        .where('payment_transaction_id', store.idParam(payment.id))
        .where('to_status', 'partially_refunded')
        .count({ n: '*' })
        .first();
      expect(Number((row as { n: unknown }).n)).toBe(1);

      // The application records its own refund's outcome: the total stays 2500, not 5000.
      await h.payments().completeRefund('rf_mf', 'succeeded', '309963', h.context);
      payment = await find(h, pipelineReference);
      expect(payment.refunded.minor).toBe(2500n);
      expect(store.refundable(payment).minor).toBe(7500n);
      await expectCode(h.payments().refund(pipelineReference, refundOf(7501, ''), h.context), 'refund_exceeds_paid');
    });
  });
});
