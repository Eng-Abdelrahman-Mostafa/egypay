/** Port of go/scenarios_pipeline_ext_test.go. */
import { describe, expect, it } from 'vitest';
import { withTransport } from '../../src/gateway/ctx.js';
import { configWith, type Harness } from '../../src/testing/egypaytest.js';
import { engines } from '../../src/testing/egypaytest.js';
import { fakeProvider, fixture, Provider, signedWebhook, testConfig, testEnv } from '../../src/testing/providers.js';
import { scenario } from '../conformance/report.js';
import {
  TIMEOUT,
  expect2xx,
  expectStatus,
  find,
  mergeEnv,
  pipelineHarnesses,
  postWebhook,
  providerWith,
  settles,
  signingConfig,
  startPipeline,
} from './helpers.js';

/**
 * The inquiry fixture is edited so the payment isn't paid; the signed paid webhook answers 2xx and
 * the payment stays pending.
 */
async function waitsForTheInquiry(driver: string, inquiry: string, from: string, to: string): Promise<void> {
  await pipelineHarnesses(driver, null, async (h) => {
    h.context = withTransport(
      h.context,
      providerWith(driver, [], (path, body) => {
        if (path !== inquiry) return body;
        if (!body.includes(from)) expect.fail(`\`${from}\` is not in ${path}`);
        return body.split(from).join(to);
      }),
    );
    const reference = await startPipeline(h, driver);
    const webhook = signedWebhook(testConfig(driver), fixture(driver + '/webhook_paid.json'));
    const { code, body } = await postWebhook(h, driver, webhook);
    expect2xx(code, body, 'webhook');
    expect((await find(h, reference)).status, `${driver}: a webhook alone settled the payment`).toBe('pending');
  });
}

describe('pipeline scenarios (extended)', () => {
  it('S-PIPE-005 Geidea settles by inquiry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-005');
    await settles('geidea', null);
    await waitsForTheInquiry('geidea', 'geidea/order.json', '"detailedStatus": "Paid"', '"detailedStatus": "Pending"');
  });

  it('S-PIPE-006 PaySky settles by inquiry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-006');
    await settles('paysky', { merchant_id: '45374', terminal_id: '84949616' });
  });

  it('S-PIPE-007 PaySky waits for the inquiry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-007');
    const options = { merchant_id: '45374', terminal_id: '84949616' };
    await pipelineHarnesses('paysky', options, async (h) => {
      const empty = '{"Success": true, "Message": "", "TotalCountAllTransaction": 0, "Transactions": []}';
      h.context = withTransport(h.context, new Provider().respond('*/FilterTransactions*', empty));
      const reference = await startPipeline(h, 'paysky');
      const webhook = signedWebhook(signingConfig('paysky', options), fixture('paysky/webhook_paid.json'));
      const { code, body } = await postWebhook(h, 'paysky', webhook);
      expect2xx(code, body, 'webhook');
      expect((await find(h, reference)).status).toBe('pending');
    });
  });

  it('S-PIPE-008 OPay settles', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-008');
    await settles('opay', null);
  });

  it('S-PIPE-009 Fawaterak settles by inquiry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-009');
    await settles('fawaterak', null);
    await waitsForTheInquiry('fawaterak', 'fawaterak/invoice_data.json', '"paid": 1', '"paid": 0');
  });

  it('S-PIPE-010 PayTabs settles', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-010');
    await settles('paytabs', { profile_id: '12345' });
  });

  it('S-PIPE-011 XPay settles', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-011');
    await pipelineHarnesses('xpay', null, async (h: Harness) => {
      // XPay webhooks are signed now: the clock runs at the real time for the replay window.
      h.clock.set(new Date());
      h.context = withTransport(h.context, fakeProvider('xpay'));
      const reference = await startPipeline(h, 'xpay');
      const webhook = signedWebhook(testConfig('xpay'), fixture('xpay/webhook_paid.json'));
      for (let attempt = 0; attempt < 2; attempt++) {
        const { code, body } = await postWebhook(h, 'xpay', webhook);
        expect2xx(code, body, 'webhook');
        expect((await find(h, reference)).status, `after webhook ${attempt}`).toBe('paid');
      }
    });
  });

  it('S-PIPE-012 XPay returns and refund webhooks', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-012');
    await pipelineHarnesses('xpay', null, async (h) => {
      h.clock.set(new Date());
      h.context = withTransport(h.context, fakeProvider('xpay'));
      const reference = await startPipeline(h, 'xpay');
      const response = await h.get('/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6');
      expectStatus(response.status, 303, 'return');
      expect((await find(h, reference)).status, 'after the return').toBe('paid');
      const refund = {
        id: 'evt_test_refund_1',
        object: 'event',
        api_version: '2026-12-10',
        created: '2026-12-17T11:00:00.000Z',
        type: 'charge.refunded',
        livemode: false,
        data: {
          object: {
            id: 'ch_test_1a2b3c4d',
            object: 'charge',
            amount: 10000,
            amountRefunded: 2500,
            currency: 'EGP',
            refunded: false,
            paymentIntentId: 'pi_test_9f8e7d6c5b4a',
          },
        },
        request: null,
      };
      const webhook = signedWebhook(testConfig('xpay'), refund);
      const { code, body } = await postWebhook(h, 'xpay', webhook);
      expect2xx(code, body, 'refund webhook');
      expect((await find(h, reference)).status, 'after the refund webhook').toBe('paid');
    });
  });

  it('S-PIPE-013 MyFatoorah settles by inquiry', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-013');
    await settles('myfatoorah', null);
    await waitsForTheInquiry('myfatoorah', 'myfatoorah/invoice.json', '"Status": "SUCCESS"', '"Status": "INPROGRESS"');
  });

  it('S-PIPE-014 MyFatoorah returns and refund webhooks', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-014');
    await pipelineHarnesses('myfatoorah', null, async (h) => {
      h.context = withTransport(h.context, fakeProvider('myfatoorah'));
      const reference = await startPipeline(h, 'myfatoorah');
      const response = await h.get('/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173');
      expectStatus(response.status, 303, 'return');
      expect((await find(h, reference)).status, 'after the return').toBe('paid');
      const webhook = signedWebhook(testConfig('myfatoorah'), fixture('myfatoorah/webhook_refund.json'));
      const { code, body } = await postWebhook(h, 'myfatoorah', webhook);
      expect2xx(code, body, 'refund webhook');
      expect((await find(h, reference)).status, 'after the refund webhook').toBe('paid');
    });
  });

  it('S-PIPE-020 the single callback tells MyFatoorah from Kashier', { timeout: TIMEOUT }, async () => {
    scenario('S-PIPE-020');
    const env = mergeEnv(testEnv('kashier'), testEnv('myfatoorah'));
    env.EGYPAY_CALLBACK_GATEWAYS = 'kashier,myfatoorah';
    await engines(configWith(env), async (h) => {
      h.context = withTransport(h.context, fakeProvider('myfatoorah'));
      const reference = await startPipeline(h, 'myfatoorah');
      const payload = fixture('myfatoorah/webhook_paid.json');
      const webhook = signedWebhook(testConfig('myfatoorah'), payload);
      expectStatus((await h.payments().handleAnyWebhook(webhook, h.context)).status, 200, 'shared callback');
      expect((await find(h, reference)).status).toBe('paid');
      const forged = signedWebhook(testConfig('myfatoorah').credential('webhook_secret', 'not-the-secret'), payload);
      expectStatus((await h.payments().handleAnyWebhook(forged, h.context)).status, 401, 'forged');
    });
  });
});
