/** Port of go/scenarios_cards_race_test.go. */
import { describe, expect, it } from 'vitest';
import { PaymentSucceeded } from '../../src/events.js';
import { type CheckoutRequest, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { withTransport } from '../../src/gateway/ctx.js';
import type { IncomingRequest } from '../../src/gateway/gateway.js';
import { encodeJson } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import * as store from '../../src/store/store.js';
import { config, engines, type Harness } from '../../src/testing/egypaytest.js';
import { type Provider, fixture, signedWebhook, testConfig, testEnv } from '../../src/testing/providers.js';
import { scenario } from '../conformance/report.js';
import {
  TIMEOUT,
  expectStatus,
  find,
  paidTransitions,
  parallel,
  pipelineReference,
  providerWith,
  statusChangedRows,
  withAppKey,
} from './helpers.js';

const cardRaceTasks = 16;
const cardRaceCustomer = '01000000000';
const kashierOrdersURL = 'https://test-fep.kashier.io/v3/orders';

/** Run fn on every engine with kashier configured from its test config. */
function kashierCardHarnesses(fn: (h: Harness) => Promise<void>): Promise<void> {
  const c = () => config({ ...testEnv('kashier', null), EGYPAY_DRIVERS: 'backup,kashier' });
  return engines(c, async (h) => {
    withAppKey(h);
    await fn(h);
  });
}

/** Kashier's API from its fixtures with the transaction record of reference, after the answers in first. */
function kashierCardProvider(reference: string, amount100: boolean, first: [string, string][]): Provider {
  return providerWith('kashier', first, (_path, body) => {
    body = body.split('"0000000000"').join('"' + reference + '"');
    if (amount100) body = body.split('"105"').join('"100"');
    return body;
  });
}

function kashierRequest(reference: string, save: boolean): CheckoutRequest {
  const request = newCheckoutRequest(egp(10000));
  request.reference = reference;
  request.customer = { ...request.customer, id: cardRaceCustomer, first_name: 'Test', last_name: 'Customer', email: 'c@example.com', phone: '0123' };
  if (save) request.options = { ...request.options, save_card: true };
  return request;
}

/**
 * Deliver request to kashier cardRaceTasks times at once, with inquiries mixed in (an inquiry
 * may fail on a transient lock; the webhooks must still settle once).
 */
async function raceKashierWebhooks(h: Harness, request: IncomingRequest, reference: string): Promise<void> {
  const codes = new Array<number>(cardRaceTasks).fill(0);
  await parallel(cardRaceTasks, async (i) => {
    if (i % 4 === 3) {
      await h
        .payments()
        .sync(reference, h.context)
        .catch(() => undefined);
      codes[i] = 200;
      return;
    }
    codes[i] = (await h.post('/egypay/webhooks/kashier', request)).status;
  });
  codes.forEach((code, i) => expect(code, `task ${i} answered ${code} (${codes.join(',')})`).toBe(200));
}

/** reference is paid with one transition to paid and one status_changed row. */
async function settledOnce(h: Harness, reference: string): Promise<void> {
  const payment = await find(h, reference);
  expect(payment.status, reference).toBe('paid');
  expect(await paidTransitions(h, payment.id), `${reference}: transitions to paid`).toBe(1);
  expect(await statusChangedRows(h, payment.id), `${reference}: status_changed outbox rows`).toBe(1);
}

async function cardsOf(h: Harness, customer: string): Promise<number> {
  const row = await h.db.table(store.SavedCards).where('customer', customer).count({ n: '*' }).first();
  return Number((row as { n: unknown }).n);
}

function ordersSent(p: Provider): number {
  return p.sent().filter((r) => r.url === kashierOrdersURL).length;
}

describe('card race scenarios', () => {
  it('S-CONC-011 parallel Kashier webhooks save one card and settle once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-011');
    await kashierCardHarnesses(async (h) => {
      const provider = kashierCardProvider(pipelineReference, false, []);
      h.context = withTransport(h.context, provider);
      const payments = h.payments();
      const reference = (await payments.checkout('kashier', kashierRequest(pipelineReference, true), h.context)).payment.reference;
      const hook = signedWebhook(testConfig('kashier'), fixture('kashier/webhook_paid.json'));
      await raceKashierWebhooks(h, hook, reference);
      await settledOnce(h, reference);
      expect(await cardsOf(h, cardRaceCustomer), 'saved cards').toBe(1);

      const cards = await payments.savedCards(cardRaceCustomer, h.context);
      expect(cards.length, 'listed cards').toBe(1);
      const ok = new Array<boolean>(cardRaceTasks).fill(false);
      await parallel(cardRaceTasks, async (i) => {
        try {
          await payments.chargeSavedCard(cards[0]!.id, kashierRequest('pay_charge', false), h.context);
          ok[i] = true;
        } catch {
          ok[i] = false;
        }
      });
      expect(ok.some((v) => v), 'no charge succeeded').toBe(true);
      await settledOnce(h, 'pay_charge');
      expect(ordersSent(provider), 'the provider was charged').toBe(1);
      expect(h.events.count(PaymentSucceeded)).toBe(2);
    });
  });

  it('S-CONC-013 parallel webhooks settle a 3-D Secure token charge once', { timeout: TIMEOUT }, async () => {
    scenario('S-CONC-013');
    await kashierCardHarnesses(async (h) => {
      const signing = testConfig('kashier');
      const payments = h.payments();
      const base = h.context;

      // A card saved by an earlier payment.
      h.context = withTransport(base, kashierCardProvider(pipelineReference, true, []));
      await payments.checkout('kashier', kashierRequest(pipelineReference, true), h.context);
      const paid = signedWebhook(signing, fixture('kashier/webhook_paid.json'));
      expectStatus((await h.post('/egypay/webhooks/kashier', paid)).status, 200, 'saving webhook');
      const cards = await payments.savedCards(cardRaceCustomer, h.context);
      expect(cards.length, 'saved cards').toBe(1);

      // The charge waits for 3-D Secure.
      const pending = fixture('kashier/pay_with_token.json') as Record<string, unknown>;
      const response = pending.response as Record<string, unknown>;
      response.status = 'AUTHENTICATION_INITIATED';
      response.authentication = { redirectUrl: 'https://test-fep.kashier.io/3ds/abc' };
      h.context = withTransport(base, kashierCardProvider('pay_3ds', true, [['*/v3/orders', encodeJson(pending)]]));
      const started = await payments.chargeSavedCard(cards[0]!.id, kashierRequest('pay_3ds', false), h.context);
      expect(started.payment.status, 'the 3-D Secure charge').toBe('requires_action');

      const hook = fixture('kashier/webhook_paid.json') as Record<string, unknown>;
      const data = hook.data as Record<string, unknown>;
      data.merchantOrderId = 'pay_3ds';
      data.kashierOrderId = '00000000-0000-4000-8000-000000000008';
      data.transactionId = 'TX-3DS';
      const signed = signedWebhook(signing, hook);
      await raceKashierWebhooks(h, signed, 'pay_3ds');
      await settledOnce(h, 'pay_3ds');
      expect(h.events.count(PaymentSucceeded)).toBe(2);
    });
  });
});
