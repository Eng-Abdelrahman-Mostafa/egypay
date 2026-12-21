/** Port of go/scenarios_rules_zero_test.go (S-RULE-013: with no rules, routing is exactly 0.2's). */
import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { type Config, fromEnv, mapEnv } from '../../src/config.js';
import { testSecret } from '../../src/drivers/fake.js';
import { fixed, newSchedule, percentBps } from '../../src/fees/index.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { errConnectionRefused } from '../../src/gateway/errors.js';
import { encodeJson } from '../../src/gateway/json.js';
import { card, methodJson } from '../../src/gateway/method.js';
import { type Money, egp } from '../../src/gateway/money.js';
import { type GatewayOption, type Selection, newSelection } from '../../src/intents.js';
import type { StartedPayment } from '../../src/payments.js';
import { engines, env } from '../../src/testing/egypaytest.js';
import { scenario } from '../conformance/report.js';
import { TIMEOUT, mergeEnv, usd } from './helpers.js';

/** The record of the 0.2 routing code (before routing rules existed), shared with the Rust test that wrote it. */
const zeroRulesPin = new URL('../../../../../rust/tests/fixtures/zero_rules_0_2.json', import.meta.url);

function zeroRulesArea(): Config {
  return fromEnv(
    mapEnv(
      mergeEnv(env(), {
        EGYPAY_DRIVERS: 'backup,spare,extra',
        EGYPAY_BACKUP_DRIVER: 'fake',
        EGYPAY_BACKUP_SECRET: testSecret,
        EGYPAY_BACKUP_LABEL: 'Backup cards',
        EGYPAY_BACKUP_MAX_MINOR: '30000',
        EGYPAY_SPARE_DRIVER: 'fake',
        EGYPAY_SPARE_SECRET: testSecret,
        EGYPAY_SPARE_ENABLED: 'false',
        EGYPAY_EXTRA_DRIVER: 'fake',
        EGYPAY_EXTRA_SECRET: testSecret,
        EGYPAY_EXTRA_METHODS: 'card',
        EGYPAY_ROUTE: 'fake,backup',
      }),
    ),
  );
}

function optionRecord(o: GatewayOption): Record<string, unknown> {
  return {
    gateway: o.gateway,
    driver: o.driver,
    label: o.label,
    logo: o.logo,
    method: o.method,
    total: o.total,
    surcharge: o.surcharge,
    fees: o.fees,
    min: o.min,
    max: o.max,
    available: o.available,
    reason: o.reason,
    provider_method: o.provider_method === null ? null : methodJson(o.provider_method),
    provider_charge: o.provider_charge,
    provider_label: o.provider_label,
  };
}

async function startedRecord(promise: Promise<StartedPayment>): Promise<Record<string, unknown>> {
  let started: StartedPayment;
  try {
    started = await promise;
  } catch (error) {
    return { error: error instanceof Error ? error.message : String(error) };
  }
  return {
    provider: started.payment.provider,
    amount: started.payment.amount,
    method: started.payment.method === null ? null : methodJson(started.payment.method),
    replayed: started.replayed,
    skipped: started.skipped.map((s) => ({ gateway: s.gateway, reason: s.reason, stored: s.reference !== null })),
  };
}

/** A record by its JSON form. */
function normalized(value: unknown): unknown {
  return JSON.parse(encodeJson(value));
}

describe('zero rules scenarios', () => {
  it('S-RULE-013 zero rules reproduce 0.2', { timeout: TIMEOUT }, async () => {
    scenario('S-RULE-013');
    const expected = JSON.parse(readFileSync(zeroRulesPin, 'utf8')) as Record<string, unknown>;
    await engines(zeroRulesArea, async (h) => {
      h.fake = h.egypay.fake('fake');
      const primary = h.fake;
      for (const name of ['backup', 'spare', 'extra']) h.egypay.fake(name);
      h.egypay.setFees(
        newSchedule()
          .surcharge(fixed(500n).forProvider('backup').forMethod('card'))
          .gateway(percentBps(200).named('card processing')),
      );
      const payments = h.payments();
      const record: Record<string, unknown> = {};

      const picker = async (amount: Money) => {
        const intent = await payments.createIntent(newCheckoutRequest(amount), h.context);
        return (await payments.options(intent.reference, h.context)).map(optionRecord);
      };
      record.picker_200 = await picker(egp(20000));
      record.picker_500 = await picker(egp(50000));
      record.picker_usd = await picker(usd(1000));

      const routed = (amount: Money) => startedRecord(payments.checkoutRouted(newCheckoutRequest(amount), null, h.context));
      record.routed = await routed(egp(10000));
      record.routed_usd = await routed(usd(1000));
      primary.failCheckouts(errConnectionRefused('fake'));
      record.routed_failover = await routed(egp(12000));
      record.routed_over_max = await routed(egp(40000));

      const choices: Selection[] = [
        newSelection('backup').withMethod(card),
        newSelection('extra'),
        newSelection('extra').withMethod(card),
        newSelection('spare'),
        newSelection('paymob'),
        newSelection('nope'),
      ];
      const executed: unknown[] = [];
      for (const choice of choices) {
        const intent = await payments.createIntent(newCheckoutRequest(egp(20000)), h.context);
        executed.push(await startedRecord(payments.execute(intent.reference, choice, h.context)));
      }
      record.execute = executed;

      const actual = normalized(record) as Record<string, unknown>;
      for (const key of Object.keys(expected)) expect(actual[key], `${key} differs from 0.2`).toEqual(expected[key]);
      expect(actual).toEqual(expected);
    });
  });
});
