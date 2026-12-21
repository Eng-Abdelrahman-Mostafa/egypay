/** Port of go/scenarios_pipeline_cards_test.go. */
import { describe, expect, it } from 'vitest';
import { type CheckoutRequest, type Customer, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { withTransport } from '../../src/gateway/ctx.js';
import { asError } from '../../src/gateway/errors.js';
import type { IncomingRequest } from '../../src/gateway/gateway.js';
import type { OutgoingRequest } from '../../src/gateway/http.js';
import { decodeJson, encodeJson, text } from '../../src/gateway/json.js';
import { egp } from '../../src/gateway/money.js';
import * as store from '../../src/store/store.js';
import type { Harness } from '../../src/testing/egypaytest.js';
import { Fixtures, Provider, fixture, signedWebhook, testConfig } from '../../src/testing/providers.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expect2xx, find, pipelineHarnesses, pipelineReference, postWebhook, rawFixture, withAppKey } from './helpers.js';

const pipeOrdersURL = 'https://test-fep.kashier.io/v3/orders';

/** A scripted provider answer that wins over the fixtures. */
interface PipeAnswer {
  pattern: string;
  status: number;
  body: string;
}

/** Kashier's API from its fixtures, with the transaction record moved to reference, after the answers in first. */
function pipeKashier(reference: string, ...first: PipeAnswer[]): Provider {
  const p = new Provider();
  for (const a of first) p.respondStatus(a.pattern, a.status, a.body);
  for (const [path, pattern] of Fixtures) {
    if (pattern === '' || !path.startsWith('kashier/')) continue;
    let body = rawFixture(path);
    if (path === 'kashier/transactions.json') body = body.split('"0000000000"').join('"' + reference + '"');
    p.respond(pattern, body);
  }
  return p;
}

function pipeCustomer(base: Customer, id: string, phone: string): Customer {
  return { ...base, id, first_name: 'Test', last_name: 'Customer', email: 'customer@example.com', phone };
}

/** A save-card checkout of 10000 with reference pay_fixture. */
function pipeSaveCardCheckout(id: string, phone: string): CheckoutRequest {
  const request = newCheckoutRequest(egp(10000));
  request.reference = pipelineReference;
  request.customer = pipeCustomer(request.customer, id, phone);
  request.options = { ...request.options, save_card: true };
  return request;
}

function pipeCharge(reference: string, id: string, phone: string): CheckoutRequest {
  const request = newCheckoutRequest(egp(10000));
  request.reference = reference;
  request.customer = pipeCustomer(request.customer, id, phone);
  return request;
}

/** Run fn on every engine with kashier configured from its test config and an application key for card tokens. */
function pipeKashierHarnesses(fn: (h: Harness) => Promise<void>): Promise<void> {
  return pipelineHarnesses('kashier', null, async (h) => {
    withAppKey(h);
    await fn(h);
  });
}

/** Run the saved-card checkout for the customer and post the signed paid webhook (2xx), with provider answering. */
async function pipeSavedCardCheckout(h: Harness, provider: Provider, id: string, phone: string): Promise<IncomingRequest> {
  h.context = withTransport(h.context, provider);
  await h.payments().checkout('kashier', pipeSaveCardCheckout(id, phone), h.context);
  const hook = signedWebhook(testConfig('kashier'), fixture('kashier/webhook_paid.json'));
  const { code, body } = await postWebhook(h, 'kashier', hook);
  expect2xx(code, body, 'saved-card webhook');
  expect((await find(h, pipelineReference)).status, 'saved-card checkout').toBe('paid');
  return hook;
}

function pipeSent(p: Provider, match: (r: OutgoingRequest) => boolean): number {
  return p.sent().filter(match).length;
}

/** Save the customer's card through the saved-card checkout and return its id. */
async function pipeSavedCard(h: Harness, id: string, phone: string): Promise<bigint> {
  await pipeSavedCardCheckout(h, pipeKashier(pipelineReference), id, phone);
  const cards = await h.payments().savedCards('01000000000', h.context);
  expect(cards.length).toBe(1);
  return cards[0]!.id;
}

describe('pipeline card scenarios', () => {
  it('S-PIPE-015 Kashier saves the card then charges it', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-015');
    await pipeKashierHarnesses(async (h) => {
      const provider = pipeKashier(pipelineReference);
      const hook = await pipeSavedCardCheckout(h, provider, '01000000000', '01234567891');
      expect(pipeSent(provider, (r) => r.url.includes('/v3/cards/customer')), "the customer's cards were fetched").toBeGreaterThan(0);
      const cards = await h.payments().savedCards('01000000000', h.context);
      expect(cards.length).toBe(1);
      expect(cards[0]!.provider).toBe('kashier');
      expect(cards[0]!.lastFour).toBe('2346');
      // The provider retries: one card.
      const { code, body } = await postWebhook(h, 'kashier', hook);
      expect2xx(code, body, 'repeated webhook');
      expect((await h.payments().savedCards('01000000000', h.context)).length, 'cards after the retry').toBe(1);

      // Charging it settles on creation, from what Kashier says it charged.
      const charged = await h.payments().chargeSavedCard(cards[0]!.id, pipeCharge('pay_charge', '01000000000', '01234567891'), h.context);
      expect(charged.payment.status).toBe('paid');
      expect(charged.payment.providerReference).toBe('00000000-0000-4000-8000-000000000008');
      const tokenSent = pipeSent(provider, (r) => {
        if (r.url !== pipeOrdersURL || r.body === null) return false;
        let body: unknown;
        try {
          body = decodeJson(r.body);
        } catch {
          return false;
        }
        return text(body, '/paymentMethod/card/cardToken') === '00000000-0000-4000-8000-000000000001';
      });
      expect(tokenSent, 'orders that carried the card token').toBe(1);
    });
  });

  it("S-PIPE-016 Kashier keeps no card missing from the customer's list", { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-016');
    await pipeKashierHarnesses(async (h) => {
      await pipeSavedCardCheckout(h, pipeKashier(pipelineReference), 'another-customer', '0123');
      expect(await h.payments().savedCards('another-customer', h.context)).toEqual([]);
    });
  });

  it('S-PIPE-017 Kashier settles when the card lookup fails', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-017');
    const answers = [
      { status: 500, body: '{"message": "down"}' },
      // Kashier hasn't recorded the payment yet.
      { status: 200, body: '{"body": []}' },
    ];
    for (const answer of answers) {
      await pipeKashierHarnesses(async (h) => {
        const provider = pipeKashier(
          pipelineReference,
          { pattern: '*/v3/payment/sessions/*/payment', status: answer.status, body: answer.body },
          { pattern: '*/v2/aggregator/transactions*', status: answer.status, body: answer.body },
        );
        // The signed outcome settles it, exactly as without a saved card.
        await pipeSavedCardCheckout(h, provider, '01000000000', '01234567891');
        expect(await h.payments().savedCards('01000000000', h.context)).toEqual([]);
        expect(pipeSent(provider, (r) => r.url.includes('/v3/cards/customer')), "the customer's cards were requested").toBe(0);
      });
    }
  });

  it('S-PIPE-018 an ambiguous token charge is never sent twice', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-018');
    await pipeKashierHarnesses(async (h) => {
      const card = await pipeSavedCard(h, '01000000000', '01234567891');

      // The pay-with-token call breaks after it was sent: Kashier may have charged (its records
      // show the charge, for the amount asked).
      const records = fixture('kashier/transactions.json') as Record<string, unknown>;
      const record = (records.body as unknown[])[0] as Record<string, unknown>;
      record.merchantOrderId = 'pay_charge';
      record.totalAuthorizedAmount = '100';
      record.totalCapturedAmount = '100';
      const provider = pipeKashier(
        'pay_charge',
        { pattern: '*/v3/orders', status: 502, body: 'bad gateway' },
        { pattern: '*/v2/aggregator/transactions*', status: 200, body: encodeJson(records) },
      );
      h.context = withTransport(h.context, provider);
      let failure: unknown = null;
      try {
        await h.payments().chargeSavedCard(card, pipeCharge('pay_charge', '01000000000', '01234567891'), h.context);
      } catch (error) {
        failure = error;
      }
      expect(failure, 'the charge succeeded').not.toBeNull();
      const ge = asError(failure);
      expect(ge.isAmbiguous() && !ge.allowsFailover(), `charge error ${ge.code} (ambiguous and no failover expected)`).toBe(true);
      const payment = await find(h, 'pay_charge');
      expect(payment.status).toBe('pending');
      expect(payment.providerReference).toBeNull();
      // Retrying the same reference doesn't charge again.
      await h
        .payments()
        .chargeSavedCard(card, pipeCharge('pay_charge', '01000000000', '01234567891'), h.context)
        .catch(() => undefined);
      expect(pipeSent(provider, (r) => r.url === pipeOrdersURL), 'charges sent').toBe(1);

      // Kashier's records show it went through: the sync settles it by the reference.
      const synced = await h.payments().sync('pay_charge', h.context);
      expect(synced?.status).toBe('paid');
      expect(synced?.providerReference).toBe('00000000-0000-4000-8000-000000000002');
      expect(
        pipeSent(provider, (r) => r.url.includes('/v2/aggregator/transactions') && r.url.includes('search=pay_charge')),
        'the transaction search was made by the reference',
      ).toBeGreaterThan(0);
      expect(pipeSent(provider, (r) => r.url.includes('/v3/payment/sessions/')), 'session lookups').toBe(0);
    });
  });

  it('S-PIPE-019 a token charge awaiting 3-D Secure settles once', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-019');
    await pipeKashierHarnesses(async (h) => {
      const card = await pipeSavedCard(h, '01000000000', '01234567891');

      const pending = fixture('kashier/pay_with_token.json') as Record<string, unknown>;
      const response = pending.response as Record<string, unknown>;
      response.status = 'AUTHENTICATION_INITIATED';
      response.authentication = { redirectUrl: 'https://test-fep.kashier.io/3ds/abc' };
      h.context = withTransport(h.context, pipeKashier('pay_3ds', { pattern: '*/v3/orders', status: 200, body: encodeJson(pending) }));
      const started = await h.payments().chargeSavedCard(card, pipeCharge('pay_3ds', '01000000000', '0123'), h.context);
      expect(started.payment.status).toBe('requires_action');

      // The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
      const paid = fixture('kashier/webhook_paid.json') as Record<string, unknown>;
      const data = paid.data as Record<string, unknown>;
      data.merchantOrderId = 'pay_3ds';
      data.kashierOrderId = '00000000-0000-4000-8000-000000000008';
      data.transactionId = 'TX-3DS';
      const hook = signedWebhook(testConfig('kashier'), paid);
      for (let i = 0; i < 2; i++) {
        const { code, body } = await postWebhook(h, 'kashier', hook);
        expect2xx(code, body, '3-D Secure webhook');
      }
      expect((await find(h, 'pay_3ds')).status).toBe('paid');
      const row = await h.db
        .table(store.Events)
        .where('payment_transaction_id', store.idParam(started.payment.id))
        .where('to_status', 'paid')
        .count({ n: '*' })
        .first();
      expect(Number((row as { n: unknown }).n), 'history rows to paid').toBe(1);
    });
  });
});
