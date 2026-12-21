/** Port of go/scenarios_international_test.go. */
import { describe, expect, it } from 'vitest';
import { headers as paypalHeaders } from '../../src/drivers/paypal.js';
import { signatureHeader as stripeSignatureHeader, signatureHeaderValue as stripeSignatureHeaderValue } from '../../src/drivers/stripe.js';
import { PaymentDisputed, PaymentSucceeded } from '../../src/events.js';
import { type CheckoutRequest, actionLink, newCheckoutRequest } from '../../src/gateway/checkout.js';
import type { Config } from '../../src/config.js';
import { withTransport } from '../../src/gateway/ctx.js';
import { type IncomingRequest as Incoming, IncomingRequest, newRefundRequest } from '../../src/gateway/gateway.js';
import type { OutgoingRequest } from '../../src/gateway/http.js';
import { decodeJson, encodeJson } from '../../src/gateway/json.js';
import { StaticKeyStore } from '../../src/gateway/keys.js';
import * as store from '../../src/store/store.js';
import { config, engines, type Harness } from '../../src/testing/egypaytest.js';
import { type Provider, fakeProvider, fixture, signedWebhook, testConfig, testEnv } from '../../src/testing/providers.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, find, paidOnce, parallel, providerWith, raceTasks, raceWebhooks, rawFixture, usd, withAppKey } from './helpers.js';

/** The payment the recorded PayPal fixtures belong to (order 5O190127TN364715T, capture 2GG279541U471931P). */
const paypalTestReference = 'pay_ABCDEFGHJKMNPQRSTVWXYZ23';

/** The certificate URL the recorded PayPal deliveries name. */
const paypalCertURL = 'https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test';

const worldRule = (gateway: string) => `{"version":"1","rules":[{"id":"world","kind":"route",
    "when":{"all":[{"attr":"customer.country","op":"exists"}]},
    "then":{"gateways":[{"gateway":"${gateway}"}],"country_sensitive":true}}]}`;

function internationalArea(driver: string, extra: Record<string, string> | null): () => Config {
  return () => {
    const env = testEnv(driver, null);
    env.EGYPAY_DRIVERS = driver;
    return config({ ...env, ...(extra ?? {}) });
  };
}

/**
 * Stripe answered from its fixtures, with the test clock set to now: the signed webhook helper
 * signs at the current time, inside Stripe's replay window.
 */
function stripeProvider(h: Harness): Provider {
  h.clock.set(new Date());
  const http = fakeProvider('stripe');
  h.context = withTransport(h.context, http);
  return http;
}

function outgoingHeader(r: OutgoingRequest, name: string): string {
  return r.headers.find((h) => h.name.toLowerCase() === name.toLowerCase())?.value ?? '';
}

function sentTo(p: Provider, suffix: string): OutgoingRequest[] {
  return p.sent().filter((r) => r.url.endsWith(suffix));
}

const bodyText = (r: OutgoingRequest) => (r.body === null ? '' : r.body.toString('utf8'));

function usdRequest(minor: number, reference: string): CheckoutRequest {
  const request = newCheckoutRequest(usd(minor));
  if (reference !== '') request.reference = reference;
  request.return_url = 'https://shop.example/return';
  return request;
}

function countryRequest(minor: number, country: string, key: string): CheckoutRequest {
  const request = usdRequest(minor, '');
  request.idempotency_key = key;
  request.customer = { ...request.customer, country };
  return request;
}

/** Deliver request raceTasks times at once; every delivery must answer 200. */
async function deliverConcurrently(h: Harness, driver: string, request: Incoming): Promise<void> {
  const statuses: number[] = new Array(raceTasks).fill(0);
  await parallel(raceTasks, async (i) => {
    statuses[i] = (await h.payments().handleWebhook(driver, request, h.context)).status;
  });
  for (const status of statuses) expect(status, `${driver}: statuses ${statuses.join(',')}`).toBe(200);
}

async function reviewRows(h: Harness, id: bigint): Promise<number> {
  const row = await h.db
    .table(store.Outbox)
    .where('payment_transaction_id', store.idParam(id))
    .where('kind', 'needs_review')
    .count({ n: '*' })
    .first();
  return Number((row as { n: unknown }).n);
}

describe('international scenarios', () => {
  it('S-INTL-001 parallel Stripe webhooks', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-001');
    await engines(internationalArea('stripe', null), async (h) => {
      const http = stripeProvider(h);
      const payments = h.payments();
      const started = await payments.checkout('stripe', usdRequest(2073, 'pay_fixture'), h.context);
      expect(started.checkout.action === null ? undefined : actionLink(started.checkout.action)).toBe('https://checkout.stripe.com/c/pay/cs_test_fixture');
      const create = http.sent()[0];
      expect(outgoingHeader(create, 'Stripe-Version')).toBe('2026-12-16.endive');
      expect(outgoingHeader(create, 'Idempotency-Key')).toBe('egypay:pay_fixture:checkout');

      const signing = testConfig('stripe');
      const paid = fixture('stripe/webhook_paid.json');
      const request = signedWebhook(signing, paid);
      await raceWebhooks(h, 'stripe', request, 'pay_fixture');
      await paidOnce(h, 'pay_fixture');
      expect((await payments.handleWebhook('stripe', request, h.context)).status, 'redelivery').toBe(200);
      let payment = await paidOnce(h, 'pay_fixture');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      expect(payment.amount).toEqual(usd(2073));

      // A dispute, delivered many times at once: one event.
      const dispute = signedWebhook(signing, fixture('stripe/webhook_dispute.json'));
      await deliverConcurrently(h, 'stripe', dispute);
      expect(h.events.count(PaymentDisputed)).toBe(1);

      // A forged delivery is refused before anything is looked up.
      const forged = IncomingRequest.post(encodeJson(paid)).withHeader(
        stripeSignatureHeader,
        stripeSignatureHeaderValue('whsec_other', 1n, Buffer.from('{}')),
      );
      expect((await payments.handleWebhook('stripe', forged, h.context)).status, 'forged delivery').toBe(401);

      const refundRequest = newRefundRequest(usd(500));
      refundRequest.refund_reference = 'rf_stripe';
      const refund = await payments.refund('pay_fixture', refundRequest, h.context);
      expect(refund.status).toBe('succeeded');
      const calls = sentTo(http, '/v1/refunds');
      expect(calls.length).toBe(1);
      expect(outgoingHeader(calls[0], 'Idempotency-Key')).toBe('egypay:rf_stripe:refund');

      // Stripe's own refund event, delivered many times at once, counts nothing twice.
      const refunded = {
        id: 'evt_test_fixture_refunded',
        object: 'event',
        api_version: '2026-12-16.endive',
        type: 'charge.refunded',
        data: {
          object: {
            id: 'ch_test_fixture',
            object: 'charge',
            amount: 2073,
            amount_refunded: 500,
            currency: 'usd',
            payment_intent: 'pi_test_fixture',
            metadata: { egypay_reference: 'pay_fixture' },
          },
        },
      };
      await raceWebhooks(h, 'stripe', signedWebhook(signing, refunded), 'pay_fixture');
      payment = await find(h, 'pay_fixture');
      expect(payment.status).toBe('partially_refunded');
      expect(payment.refunded).toEqual(usd(500));
    });
  });

  it('S-INTL-002 a Stripe card saved from the webhook', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-002');
    await engines(internationalArea('stripe', null), async (h) => {
      withAppKey(h);
      const http = stripeProvider(h);
      const payments = h.payments();
      const customer = {
        id: 'cust-1',
        first_name: 'Test',
        last_name: 'Customer',
        email: 'c@example.com',
        phone: '0123',
        city: null,
        street: null,
        country: null,
      };
      const request = usdRequest(2073, 'pay_fixture');
      request.customer = customer;
      request.options.save_card = true;
      await payments.checkout('stripe', request, h.context);
      let form = bodyText(http.sent()[0]);
      expect(form).toContain('customer_creation=always');
      expect(form).toContain('payment_intent_data%5Bsetup_future_usage%5D=off_session');

      // Only the signed webhook arrives: the card comes from the inquiry it triggers.
      const webhook = signedWebhook(testConfig('stripe'), fixture('stripe/webhook_paid.json'));
      expect((await payments.handleWebhook('stripe', webhook, h.context)).status, 'webhook').toBe(200);
      const payment = await paidOnce(h, 'pay_fixture');
      const inquiry = http.sent().find((r) => r.method === 'GET');
      expect(inquiry, 'no inquiry').toBeDefined();
      for (const expand of [
        'expand%5B%5D=payment_intent&',
        'expand%5B%5D=payment_intent.latest_charge.balance_transaction',
        'expand%5B%5D=payment_intent.payment_method',
      ]) {
        expect(inquiry!.url + '&', `inquiry lacks ${expand}`).toContain(expand);
      }
      expect(payment.payerCountry).toBe('DE');
      expect(payment.settled).toEqual(usd(1983));
      const cards = await payments.savedCards('cust-1', h.context);
      expect(cards.length).toBe(1);
      expect(cards[0].providerCustomer).toBe('cus_test_fixture');
      expect(cards[0].lastFour).toBe('4242');

      const charge = usdRequest(2073, 'pay_charge');
      charge.customer = customer;
      const charged = await payments.chargeSavedCard(cards[0].id, charge, h.context);
      expect(charged.payment.status).toBe('paid');
      const calls = sentTo(http, '/v1/payment_intents');
      expect(calls.length, 'off-session charges').toBe(1);
      form = bodyText(calls[0]);
      for (const field of ['customer=cus_test_fixture', 'payment_method=pm_test_fixture', 'off_session=true', 'confirm=true']) {
        expect(form, `charge form lacks ${field}`).toContain(field);
      }
      expect(outgoingHeader(calls[0], 'Idempotency-Key')).toBe('egypay:pay_charge:charge');
    });
  });

  it('S-INTL-003 a Stripe card from another country', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-003');
    await engines(internationalArea('stripe', { EGYPAY_ROUTING_RULES: worldRule('stripe') }), async (h) => {
      stripeProvider(h);
      const started = await h.payments().checkoutRouted(countryRequest(2073, 'FR', 'order-fr'), null, h.context);
      const reference = started.payment.reference;
      expect(started.payment.routingRule).toBe('world');
      const paid = decodeJson(rawFixture('stripe/webhook_paid.json').replaceAll('pay_fixture', reference));
      const request = signedWebhook(testConfig('stripe'), paid);
      // One delivery first, so the webhook (not a racing inquiry) settles it.
      expect((await h.payments().handleWebhook('stripe', request, h.context)).status, 'webhook').toBe(200);
      await raceWebhooks(h, 'stripe', request, reference);
      const payment = await paidOnce(h, reference);
      expect(payment.payerCountry).toBe('DE');
      expect(payment.needsReview).toBe(true);
      expect(await reviewRows(h, payment.id)).toBe(1);
    });
  });

  it('S-INTL-004 parallel PayPal webhooks', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-004');
    await paypalHarnesses(paypalTolerance, async (h) => {
      await startPayPal(h);
      const request = paypalDelivery('capture_completed');
      await raceWebhooks(h, 'paypal', request, paypalTestReference);
      await paidOnce(h, paypalTestReference);
      expect((await h.payments().handleWebhook('paypal', request, h.context)).status, 'redelivery').toBe(200);
      await paidOnce(h, paypalTestReference);
      expect(h.events.count(PaymentSucceeded)).toBe(1);

      // One changed byte and the signature no longer holds.
      const body = Buffer.from(request.body);
      body[body.length - 10] ^= 1;
      const forged = IncomingRequest.post(body);
      for (const name of paypalHeaders) forged.withHeader(name, request.header(name) ?? '');
      expect((await h.payments().handleWebhook('paypal', forged, h.context)).status, 'forged delivery').toBe(401);
    });
  });

  it('S-INTL-005 an approved PayPal order is captured once', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-005');
    await paypalHarnesses(paypalTolerance, async (h, http) => {
      await startPayPal(h);
      // The return, the approval webhook and reconciliation all reach the order at once.
      await parallel(raceTasks, async () => {
        try {
          await h.payments().sync(paypalTestReference, h.context);
        } catch {
          // ignored
        }
      });
      await paidOnce(h, paypalTestReference);
      const captures = sentTo(http, '/capture');
      expect(captures.length, 'capture calls').toBe(1);
      expect(outgoingHeader(captures[0], 'PayPal-Request-Id')).toBe('egypay:' + paypalTestReference + ':complete');
      expect(h.events.count(PaymentSucceeded)).toBe(1);
      let payment = await find(h, paypalTestReference);
      expect(payment.payerCountry).toBe('DE');
      expect(payment.settled).toEqual(usd(1970));
      expect(payment.transactionId).toBe('2GG279541U471931P');

      // From now on PayPal reports the captured order.
      const captured = rawFixture('paypal/order_capture.json');
      const after = providerWith(
        'paypal',
        [
          ['*/v2/checkout/orders/*/capture', captured],
          ['*/v2/checkout/orders/*', captured],
        ],
        null,
      );
      h.context = withTransport(h.context, after);
      const refundRequest = newRefundRequest(usd(500));
      refundRequest.refund_reference = 'rf_paypal';
      const refund = await h.payments().refund(paypalTestReference, refundRequest, h.context);
      expect(refund.status).toBe('succeeded');
      const calls = sentTo(after, '/v2/payments/captures/2GG279541U471931P/refund');
      expect(calls.length).toBe(1);
      expect(outgoingHeader(calls[0], 'PayPal-Request-Id')).toBe('egypay:rf_paypal:refund');

      // PayPal's own refund event, many times at once: the total stays 5.00.
      await raceWebhooks(h, 'paypal', paypalDelivery('capture_refunded'), paypalTestReference);
      payment = await find(h, paypalTestReference);
      expect(payment.status).toBe('partially_refunded');
      expect(payment.refunded).toEqual(usd(500));

      // A reversal is a dispute: one event, however often it arrives.
      await deliverConcurrently(h, 'paypal', paypalDelivery('capture_reversed'));
      expect(h.events.count(PaymentDisputed)).toBe(1);
      // One token for everything.
      expect(sentTo(http, '/v1/oauth2/token').length + sentTo(after, '/v1/oauth2/token').length, 'token requests').toBeLessThanOrEqual(1);
    });
  });

  it('S-INTL-006 parallel PayPal approvals capture once', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-006');
    await paypalHarnesses(paypalTolerance, async (h, http) => {
      await startPayPal(h);
      await raceWebhooks(h, 'paypal', paypalDelivery('order_approved'), paypalTestReference);
      await paidOnce(h, paypalTestReference);
      expect(sentTo(http, '/capture').length, 'capture calls').toBe(1);
      expect(h.events.count(PaymentSucceeded)).toBe(1);
    });
  });

  it('S-INTL-007 a PayPal payer from another country', { timeout: TIMEOUT }, async () => {
    scenario('S-INTL-007');
    await paypalHarnesses({ EGYPAY_ROUTING_RULES: worldRule('paypal') }, async (h, http) => {
      const started = await h.payments().checkoutRouted(countryRequest(2073, 'FR', 'order-fr'), null, h.context);
      const reference = started.payment.reference;
      const failures: unknown[] = [];
      await parallel(raceTasks, async () => {
        try {
          await h.payments().sync(reference, h.context);
        } catch (error) {
          failures.push(error);
        }
      });
      expect(failures.length, `inquiries failed: ${failures.length > 0 ? String(failures[0]) : ''}`).toBe(0);
      const payment = await paidOnce(h, reference);
      expect(sentTo(http, '/capture').length, 'capture calls').toBe(1);
      expect(payment.payerCountry).toBe('DE');
      expect(payment.needsReview).toBe(true);
      expect(await reviewRows(h, payment.id)).toBe(1);
    });
  });
});

/** A recorded, signed PayPal webhook delivery. */
function paypalDelivery(name: string): Incoming {
  const file = JSON.parse(rawFixture('paypal/deliveries.json')) as {
    deliveries: Record<string, { body: string; headers: Record<string, string> }>;
  };
  const delivery = file.deliveries[name];
  if (delivery === undefined) throw new Error(`no PayPal delivery ${name}`);
  const request = IncomingRequest.post(delivery.body).withHeader('content-type', 'application/json');
  for (const [header, value] of Object.entries(delivery.headers)) request.withHeader(header, value);
  return request;
}

/** The PayPal area setup: the key store serves the test certificate. */
function paypalHarnesses(extra: Record<string, string>, fn: (h: Harness, http: Provider) => Promise<void>): Promise<void> {
  return engines(internationalArea('paypal', extra), async (h) => {
    const cert = Buffer.from(rawFixture('paypal/test-cert.pem'), 'utf8');
    h.egypay.setKeyStore(new StaticKeyStore(new Map([[paypalCertURL, cert]])));
    const http = fakeProvider('paypal');
    h.context = withTransport(h.context, http);
    await fn(h, http);
  });
}

async function startPayPal(h: Harness): Promise<void> {
  const started = await h.payments().checkout('paypal', usdRequest(2073, paypalTestReference), h.context);
  expect(started.checkout.action === null ? undefined : actionLink(started.checkout.action)).toBe(
    'https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T',
  );
}

const paypalTolerance = { EGYPAY_PAYPAL_WEBHOOK_TOLERANCE: '0' };
