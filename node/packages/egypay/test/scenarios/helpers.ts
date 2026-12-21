/** Helpers shared by the scenario tests (the Go test package's shared functions). */
import { readFileSync } from 'node:fs';
import { expect } from 'vitest';
import { type Config, fromEnv, mapEnv } from '../../src/config.js';
import { testSecret } from '../../src/drivers/fake.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import type { DriverConfig } from '../../src/gateway/config.js';
import { withTransport } from '../../src/gateway/ctx.js';
import { type IncomingRequest, newRefundRequest, type RefundRequest } from '../../src/gateway/gateway.js';
import { type Money, egp } from '../../src/gateway/money.js';
import { Cipher, type Crypt, generateKey, newCrypt } from '../../src/settings/crypt.js';
import * as store from '../../src/store/store.js';
import type { PaymentTransaction } from '../../src/store/store.js';
import { code, config, engines, env, type Harness } from '../../src/testing/egypaytest.js';
import { Fixtures, fakeProvider, fixture, Provider, signedWebhook, testConfig, testEnv } from '../../src/testing/providers.js';

/** The per-test timeout of tests that loop over the engines. */
export const TIMEOUT = 120_000;

export async function expectCode(promise: Promise<unknown>, expected: string): Promise<void> {
  expect(await code(promise)).toBe(expected);
}

export function refundOf(minor: number, reference: string): RefundRequest {
  const r = newRefundRequest(egp(minor));
  if (reference !== '') r.refund_reference = reference;
  return r;
}

/** A checked out payment settled by an inquiry that reports paid. */
export async function paidPayment(h: Harness, minor: number): Promise<PaymentTransaction> {
  const started = await h.checkout(minor);
  h.fake.setStatus(started.payment.reference, 'paid');
  const payment = await h.payments().sync(started.payment.reference, h.context);
  expect(payment?.status).toBe('paid');
  return payment!;
}

export function find(h: Harness, reference: string): Promise<PaymentTransaction> {
  return h.payments().findOrFail(reference, h.context);
}

export function expectStatus(got: number, want: number, what: string): void {
  expect(got, what).toBe(want);
}

export function mergeEnv(base: Record<string, string>, extra: Record<string, string>): Record<string, string> {
  return { ...base, ...extra };
}

/** The routing area setup: fake (default), backup and spare, all on the fake driver with the test secret, routed in that order. */
export function routingEnv(): Record<string, string> {
  return mergeEnv(env(), {
    EGYPAY_DRIVERS: 'backup,spare',
    EGYPAY_BACKUP_DRIVER: 'fake',
    EGYPAY_BACKUP_SECRET: testSecret,
    EGYPAY_BACKUP_LABEL: 'Backup cards',
    EGYPAY_BACKUP_LOGO: 'backup',
    EGYPAY_SPARE_DRIVER: 'fake',
    EGYPAY_SPARE_SECRET: testSecret,
    EGYPAY_ROUTE: 'fake,backup,spare',
  });
}

export function routingArea(): Config {
  return fromEnv(mapEnv(routingEnv()));
}

export const pipelineReference = 'pay_fixture';

/** Post a provider's webhook (its query, headers and body) to the driver's route. */
export async function postWebhook(h: Harness, driver: string, request: IncomingRequest): Promise<{ code: number; body: string }> {
  let path = '/egypay/webhooks/' + driver;
  if (request.query.length > 0) {
    // url.Values.Encode sorts by key.
    const pairs = [...request.query].sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
    const query = new URLSearchParams();
    for (const pair of pairs) query.append(pair.name, pair.value);
    path += '?' + query.toString();
  }
  const response = await h.post(path, request);
  return { code: response.status, body: response.body };
}

/**
 * Check out 10000 EGP on driver against its fixtures, then post the signed paid webhook twice:
 * the payment is paid, and stays paid.
 */
export async function settles(driver: string, options: Record<string, string> | null): Promise<void> {
  await engines(
    () => config(testEnv(driver, options)),
    async (h) => {
      h.context = withTransport(h.context, fakeProvider(driver));
      const request = newCheckoutRequest(egp(10000));
      request.reference = pipelineReference;
      request.customer = { ...request.customer, first_name: 'Test', last_name: 'Customer', email: 'customer@example.com', phone: '01234567891' };
      const started = await h.payments().checkout(driver, request, h.context);
      expect(started.payment.status).toBe('pending');
      const folder = driver === 'paymob_legacy' ? 'paymob' : driver;
      const signing = testConfig(driver);
      for (const [k, v] of Object.entries(options ?? {})) signing.option(k, v);
      const webhook = signedWebhook(signing, fixture(folder + '/webhook_paid.json'));
      for (let attempt = 0; attempt < 2; attempt++) {
        const { code, body } = await postWebhook(h, driver, webhook);
        if (code < 200 || code > 299) {
          const errors = (await h.receipts()).filter((r) => r.lastError !== null).map((r) => r.lastError);
          expect.fail(`webhook ${attempt} answered ${code} ${body}; receipt errors ${JSON.stringify(errors)}`);
        }
        expect((await find(h, pipelineReference)).status, `after webhook ${attempt}`).toBe('paid');
      }
    },
  );
}

/** Run fn on every engine with driver configured from its test config plus options (and the fake driver as the default). */
export function pipelineHarnesses(driver: string, options: Record<string, string> | null, fn: (h: Harness) => Promise<void>): Promise<void> {
  return engines(() => config(testEnv(driver, options)), fn);
}

/** Check out 10000 EGP on driver with reference pay_fixture. */
export async function startPipeline(h: Harness, driver: string): Promise<string> {
  const request = newCheckoutRequest(egp(10000));
  request.reference = pipelineReference;
  request.customer = { ...request.customer, first_name: 'Test', last_name: 'Customer', email: 'customer@example.com', phone: '01234567891' };
  const started = await h.payments().checkout(driver, request, h.context);
  expect(started.payment.status).toBe('pending');
  return started.payment.reference;
}

export function signingConfig(driver: string, options: Record<string, string> | null): DriverConfig {
  const c = testConfig(driver);
  for (const [k, v] of Object.entries(options ?? {})) c.option(k, v);
  return c;
}

export function expect2xx(code: number, body: string, what: string): void {
  if (code < 200 || code > 299) expect.fail(`${what} answered ${code} ${body}`);
}

/** The history rows that moved payment id to paid from another status. */
export async function paidTransitions(h: Harness, id: bigint): Promise<number> {
  const row = await h.db
    .table(store.Events)
    .where('payment_transaction_id', store.idParam(id))
    .where('to_status', 'paid')
    .where((q) => q.whereNull('from_status').orWhereNot('from_status', 'paid'))
    .count({ n: '*' })
    .first();
  return Number((row as { n: unknown }).n);
}

export async function statusChangedRows(h: Harness, id: bigint): Promise<number> {
  const row = await h.db
    .table(store.Outbox)
    .where('payment_transaction_id', store.idParam(id))
    .where('kind', 'status_changed')
    .count({ n: '*' })
    .first();
  return Number((row as { n: unknown }).n);
}

/** Run n tasks at once and wait for them. */
export async function parallel(n: number, task: (i: number) => Promise<void>): Promise<void> {
  await Promise.all(Array.from({ length: n }, (_, i) => Promise.resolve().then(() => task(i))));
}

/** A recorded fixture's text. */
export function rawFixture(path: string): string {
  return readFileSync(new URL('../../fixtures/' + path, import.meta.url), 'utf8');
}

/**
 * A Provider answering driver's API with its fixtures, after the answers in first (they win), with
 * edit applied to each fixture's text.
 */
export function providerWith(driver: string, first: [string, string][], edit: ((path: string, body: string) => string) | null): Provider {
  const p = new Provider();
  for (const [pattern, body] of first) p.respond(pattern, body);
  for (const [path, pattern] of Fixtures) {
    if (pattern === '' || !path.startsWith(driver + '/')) continue;
    let body = rawFixture(path);
    if (edit !== null) body = edit(path, body);
    p.respond(pattern, body);
  }
  return p;
}

/** Give the harness's manager a fresh application key for card tokens and payout destinations. */
export function withAppKey(h: Harness): Crypt {
  const crypt = newCrypt(generateKey(Cipher.AES256CBC));
  h.egypay.setEncrypter(crypt);
  return crypt;
}

/** How many tasks the race scenarios run at once. */
export const raceTasks = 16;

/**
 * Deliver request to driver raceTasks times at once, one task in four running an inquiry instead;
 * every delivery must answer 200.
 */
export async function raceWebhooks(h: Harness, driver: string, request: IncomingRequest, reference: string): Promise<void> {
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
export async function paidOnce(h: Harness, reference: string): Promise<PaymentTransaction> {
  const payment = await find(h, reference);
  expect(payment.status).toBe('paid');
  expect(await paidTransitions(h, payment.id)).toBe(1);
  expect(await statusChangedRows(h, payment.id)).toBe(1);
  return payment;
}

/** minor cents of USD. */
export function usd(minor: number | bigint): Money {
  return { minor: BigInt(minor), currency: 'USD' };
}
