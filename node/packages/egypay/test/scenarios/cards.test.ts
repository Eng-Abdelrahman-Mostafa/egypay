/** Port of go/scenarios_cards_test.go. */
import { describe, expect, it } from 'vitest';
import { testSecret, tokenFor, webhook } from '../../src/drivers/fake.js';
import { PaymentSucceeded } from '../../src/events.js';
import { type CheckoutRequest, newCheckoutRequest } from '../../src/gateway/checkout.js';
import { errTimedOut } from '../../src/gateway/errors.js';
import { egp } from '../../src/gateway/money.js';
import { PayoutPending, PayoutSucceeded, newFakePayouts, newPayoutRequest } from '../../src/payouts.js';
import * as store from '../../src/store/store.js';
import { code, engines, type Harness } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, expectCode, expectStatus, find, withAppKey } from './helpers.js';

function cardCheckout(minor: number, customer: string, save: boolean): CheckoutRequest {
  const request = newCheckoutRequest(egp(minor));
  request.customer = { ...request.customer, id: customer, first_name: 'Mona', last_name: 'Adel', email: 'mona@example.test', phone: '+201000000000' };
  if (save) request.options = { ...request.options, save_card: true };
  return request;
}

/**
 * Check out 1000 for customer with save_card and settle it with a signed webhook carrying the
 * fake's token for the reference.
 */
async function saveACard(h: Harness, customer: string): Promise<string> {
  const reference = (await h.payments().checkout('fake', cardCheckout(1000, customer, true), h.context)).payment.reference;
  const hook = webhook(testSecret, {
    reference,
    status: 'paid',
    amount_minor: 1000,
    currency: 'EGP',
    card_token: tokenFor(reference),
    card_last_four: '4242',
    card_brand: 'visa',
  });
  expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'saving webhook');
  return reference;
}

describe('card scenarios', () => {
  it('S-CARD-001 a saved card is charged on its gateway for its customer only', { timeout: TIMEOUT }, async () => {
    scenario('S-CARD-001');
    await engines(null, async (h) => {
      withAppKey(h);
      const payments = h.payments();
      const first = await saveACard(h, 'cust-1');

      const cards = await payments.savedCards('cust-1', h.context);
      expect(cards.length).toBe(1);
      const card = cards[0]!;
      expect(card.lastFour).toBe('4242');
      expect(card.provider).toBe('fake');
      expect(card.reference).toBe(first);
      expect(card.token).not.toBeNull();
      expect(card.token).not.toBe(tokenFor(first));
      expect(card.token!.includes(tokenFor(first)), 'the token is stored in plain text').toBe(false);
      const serialized = JSON.parse(JSON.stringify(card)) as Record<string, unknown>;
      expect('token' in serialized, 'the serialized card has its token').toBe(false);

      const again = webhook(testSecret, {
        event_id: 'evt_again',
        reference: first,
        status: 'paid',
        amount_minor: 1000,
        currency: 'EGP',
        card_token: tokenFor(first),
      });
      expectStatus((await h.post('/egypay/webhooks/fake', again)).status, 200, 'second webhook');
      expect((await payments.savedCards('cust-1', h.context)).length, 'cards after the second webhook').toBe(1);

      const charged = await payments.chargeSavedCard(card.id, cardCheckout(7500, 'cust-1', false), h.context);
      expect(charged.payment.status).toBe('paid');
      expect(charged.payment.provider).toBe('fake');
      const charges = h.fake.savedCardCharges();
      expect(charges.length).toBe(1);
      expect(charges[0]!.reference).toBe(charged.payment.reference);
      expect(charges[0]!.token).toBe(tokenFor(first));
      expect(h.events.count(PaymentSucceeded)).toBe(2);

      await expectCode(payments.chargeSavedCard(card.id, cardCheckout(7500, 'cust-2', false), h.context), 'invalid_request');

      await payments.deleteSavedCard(card.id, h.context);
      expect((await payments.savedCards('cust-1', h.context)).length, 'cards after deleting').toBe(0);
      await expectCode(payments.chargeSavedCard(card.id, cardCheckout(7500, 'cust-1', false), h.context), 'not_found');
    });
  });

  it('S-CARD-002 cards are kept only when asked and for a payment that succeeded', { timeout: TIMEOUT }, async () => {
    scenario('S-CARD-002');
    await engines(null, async (h) => {
      withAppKey(h);
      const payments = h.payments();
      let reference = (await payments.checkout('fake', cardCheckout(1000, 'cust-3', false), h.context)).payment.reference;
      let hook = webhook(testSecret, { reference, status: 'paid', amount_minor: 1000, currency: 'EGP', card_token: 'tok_x' });
      expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'paid webhook');
      expect((await find(h, reference)).status).toBe('paid');
      expect((await payments.savedCards('cust-3', h.context)).length, 'a card was saved without being asked').toBe(0);

      reference = (await payments.checkout('fake', cardCheckout(1000, 'cust-3', true), h.context)).payment.reference;
      hook = webhook(testSecret, { reference, status: 'failed', card_token: 'tok_y' });
      expectStatus((await h.post('/egypay/webhooks/fake', hook)).status, 200, 'failed webhook');
      expect((await find(h, reference)).status).toBe('failed');
      expect((await payments.savedCards('cust-3', h.context)).length, 'a failed payment saved a card').toBe(0);
      expect(await h.count('payment_saved_cards')).toBe(0);
    });
  });

  it('S-CARD-003 payouts are idempotent and never resent when the outcome is unknown', { timeout: TIMEOUT }, async () => {
    scenario('S-CARD-003');
    await engines(null, async (h) => {
      const crypt = withAppKey(h);
      const payouts = newFakePayouts();
      h.egypay.extendPayouts(payouts);
      const service = h.payments().payouts();
      const request = () => newPayoutRequest(egp(25000), 'wallet', '01012345678', 'payout-1').withRecipientName('Mona Adel');

      const sent = await service.send('fake', request(), h.context);
      expect(sent.destinationHint).toBe('…5678');
      expect(sent.destination === '01012345678' || sent.destination.includes('5678'), 'the destination is stored in plain text').toBe(false);
      expect(crypt.decryptString(sent.destination)).toBe('01012345678');
      const serialized = JSON.parse(JSON.stringify(sent)) as Record<string, unknown>;
      expect('destination' in serialized, 'the serialized payout has its destination').toBe(false);
      const printed = String(request());
      expect(printed.includes('01012345678'), `the request prints its destination: ${printed}`).toBe(false);

      const again = await service.send('fake', request(), h.context);
      expect(again.reference).toBe(sent.reference);
      expect(payouts.sent().length).toBe(1);

      await expectCode(service.send('fake', newPayoutRequest(egp(25000), 'wallet', '01099999999', 'payout-1'), h.context), 'idempotency_conflict');

      payouts.failNext(errTimedOut('fake'));
      const second = () => newPayoutRequest(egp(1000), 'wallet', '01011111111', 'payout-2');
      expect(await code(service.send('fake', second(), h.context)), 'a timed out payout reported success').not.toBe('');
      const pending = await service.send('fake', second(), h.context);
      expect(pending.payoutStatus()).toBe(PayoutPending);
      expect(pending.lastError).not.toBeNull();
      expect(payouts.sent().length, 'provider sends').toBe(1);

      payouts.setStatus(pending.reference, PayoutSucceeded);
      const done = await service.sync(pending.reference, h.context);
      expect(done.payoutStatus()).toBe(PayoutSucceeded);
      expect(done.completedAt).not.toBeNull();
      expect(await h.count('payment_payouts')).toBe(2);
    });
  });

  it('S-CARD-004 payout provider calls are refused inside a database transaction', { timeout: TIMEOUT }, async () => {
    scenario('S-CARD-004');
    await engines(null, async (h) => {
      withAppKey(h);
      const payouts = newFakePayouts();
      h.egypay.extendPayouts(payouts);
      const service = h.payments().payouts();
      const request = () => newPayoutRequest(egp(5000), 'wallet', '01012345678', 'payout-tx');

      // The refusal is kept and the transaction commits, so a row written before the check
      // would stay.
      let refused = '';
      await store.transaction(h.egypay.bind(h.context), async () => {
        refused = await code(service.send('fake', request(), h.context));
      });
      expect(refused).toBe('framework');
      expect(payouts.sent().length, 'sends inside a transaction').toBe(0);
      expect(await h.count('payment_payouts'), 'a refused send stored payouts').toBe(0);

      const sent = await service.send('fake', request(), h.context);
      expect(payouts.sent().length).toBe(1);
      expect(sent.payoutStatus()).toBe(PayoutPending);

      payouts.setStatus(sent.reference, PayoutSucceeded);
      await store.transaction(h.egypay.bind(h.context), async () => {
        refused = await code(service.sync(sent.reference, h.context));
      });
      expect(refused).toBe('framework');
      const still = await service.find(sent.reference, h.context);
      expect(still).not.toBeNull();
      expect(still!.payoutStatus()).toBe(PayoutPending);

      const done = await service.sync(sent.reference, h.context);
      expect(done.payoutStatus()).toBe(PayoutSucceeded);
    });
  });
});
