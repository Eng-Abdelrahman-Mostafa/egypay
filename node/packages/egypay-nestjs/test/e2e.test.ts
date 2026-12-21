import type { AddressInfo } from 'node:net';
import type { INestApplication } from '@nestjs/common';
import { NestFactory } from '@nestjs/core';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Egypay, type HttpRequest, Payments, registerRoutingAdmin, signature, store } from 'egypay';
import { env as testEnv, testdb } from 'egypay/testing';
import { RAW_BODY_MISSING, runEgypayCommand } from '../src/index.js';
import { type Recorded, TENANT, TENANT_SECRET, asyncAppModule, newRecorded, rootAppModule } from './app.js';

/** The fake driver's signature header and the test configuration's secret. */
const fake = { signatureHeader: 'x-egypay-fake-signature', testSecret: testEnv().EGYPAY_FAKE_SECRET! };

interface Booted {
  app: INestApplication;
  url: string;
  db: testdb.FreshDatabase;
  recorded: Recorded;
}

async function boot(kind: 'async' | 'root', rawBody: boolean): Promise<Booted> {
  const db = await testdb.freshDatabase('sqlite');
  const recorded = newRecorded();
  const module = kind === 'async' ? asyncAppModule(db.knex, recorded) : rootAppModule(db.knex, recorded);
  const app = await NestFactory.create(module, { rawBody, logger: false });
  await app.listen(0, '127.0.0.1');
  const { port } = app.getHttpServer().address() as AddressInfo;
  return { app, url: `http://127.0.0.1:${port}`, db, recorded };
}

async function close(b: Booted | undefined): Promise<void> {
  if (b === undefined) return;
  await b.app.close();
  await b.db.cleanup();
}

/** A fake webhook body as hand-written bytes: key order, spacing, escapes and `1.0` all differ from a re-serialization. */
function handWritten(reference: string, minor: number): Buffer {
  return Buffer.from(
    `{ "status" : "paid",\n  "reference":"${reference}", "currency": "EGP",\t"amount_minor": ${minor},` +
      ` "event_id": "evt\\u005f${reference}", "transaction_id":"txn_${reference}", "note": 1.0, "z": "\\u00e9" }`,
    'utf8',
  );
}

function sign(body: Buffer): string {
  return signature.hmacSha256Hex(fake.testSecret, body);
}

async function checkout(b: Booted, minor: number, tenant = ''): Promise<string> {
  const response = await fetch(`${b.url}/shop/checkout`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', ...(tenant === '' ? {} : { 'x-tenant': tenant }) },
    body: JSON.stringify({ minor }),
  });
  expect(response.status).toBe(201);
  const started = (await response.json()) as { reference: string; status: string; link: string | null };
  expect(started.status).toBe('pending');
  expect(started.link).toContain('fake.egypay.test');
  return started.reference;
}

async function status(b: Booted, reference: string, tenant = ''): Promise<string> {
  const response = await fetch(`${b.url}/egypay/transactions/${reference}${tenant === '' ? '' : '/' + tenant}`);
  expect(response.status).toBe(200);
  return ((await response.json()) as { status: string }).status;
}

async function receipts(b: Booted): Promise<number> {
  const row = (await b.db.knex(store.Receipts).count({ n: '*' }).first()) as { n: unknown };
  return Number(row.n);
}

describe('egypay-nestjs in a Nest application (rawBody: true, forRootAsync)', () => {
  let b: Booted;

  beforeAll(async () => {
    b = await boot('async', true);
  });

  afterAll(async () => {
    await close(b);
  });

  it('settles a payment from a webhook signed over its exact bytes, and fires the Nest event', async () => {
    const reference = await checkout(b, 5000);
    const body = handWritten(reference, 5000);
    expect(Buffer.from(JSON.stringify(JSON.parse(body.toString('utf8'))))).not.toEqual(body);
    const response = await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(response.status).toBe(200);
    expect(await status(b, reference)).toBe('paid');
    const emitted = b.recorded.emitted.filter((e) => e.name === 'PaymentSucceeded');
    expect(emitted).toHaveLength(1);
    expect((emitted[0] as { payment: { reference: string } }).payment.reference).toBe(reference);
    expect(b.recorded.callback).toContain('PaymentSucceeded');
    expect(b.recorded.callback).toContain('WebhookReceived');
  });

  it('reads the unparsed stream for a content type no body parser takes (the single callback URL)', async () => {
    const reference = await checkout(b, 7000);
    const body = handWritten(reference, 7000);
    const response = await fetch(`${b.url}/egypay/callback`, {
      method: 'POST',
      headers: { 'content-type': 'text/plain', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(response.status).toBe(200);
    expect(await status(b, reference)).toBe('paid');
  });

  it('rejects a forged webhook and changes nothing', async () => {
    const reference = await checkout(b, 3000);
    const before = await receipts(b);
    const emittedBefore = b.recorded.emitted.length;
    const body = handWritten(reference, 3000);
    const forged = signature.hmacSha256Hex('not-the-secret', body);
    const response = await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: forged },
      body,
    });
    expect(response.status).toBeGreaterThanOrEqual(400);
    expect(response.status).toBeLessThan(500);
    expect(await status(b, reference)).toBe('pending');
    expect(await receipts(b)).toBe(before);
    expect(b.recorded.emitted.length).toBe(emittedBefore);
    expect(b.recorded.callback).toContain('WebhookRejected');

    // A body changed after signing is refused too.
    const tampered = Buffer.from(body.toString('utf8').replace('3000', '30'), 'utf8');
    const second = await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: sign(body) },
      body: tampered,
    });
    expect(second.status).toBeGreaterThanOrEqual(400);
    expect(second.status).toBeLessThan(500);
    expect(await status(b, reference)).toBe('pending');
  });

  it("settles a tenant's payment through the tenant's URL with the tenant's own secret", async () => {
    const reference = await checkout(b, 2500, TENANT);
    const body = handWritten(reference, 2500);
    const central = await fetch(`${b.url}/egypay/webhooks/fake/${TENANT}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(central.status).toBeGreaterThanOrEqual(400);
    expect(central.status).toBeLessThan(500);
    expect(await status(b, reference, TENANT)).toBe('pending');

    const response = await fetch(`${b.url}/egypay/webhooks/fake/${TENANT}`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: signature.hmacSha256Hex(TENANT_SECRET, body) },
      body,
    });
    expect(response.status).toBe(200);
    expect(await status(b, reference, TENANT)).toBe('paid');
    expect((await fetch(`${b.url}/egypay/transactions/${reference}`)).status).toBe(404);
    expect((await fetch(`${b.url}/egypay/transactions/${reference}/nobody`)).status).toBe(404);
  });

  it('refuses the routing admin routes without the permission and lets the admitted actor through', async () => {
    const refused = await fetch(`${b.url}/egypay/routing/rules`);
    expect(refused.status).toBe(403);
    expect(b.recorded.admin.at(-1)).toEqual({ action: 'rules.list', tenant: '', method: 'GET' });

    const refusedTenant = await fetch(`${b.url}/egypay/routing/simulate/t1`, { method: 'POST', body: '{}' });
    expect(refusedTenant.status).toBe(403);
    expect(b.recorded.admin.at(-1)).toEqual({ action: 'simulate', tenant: 't1', method: 'POST' });

    // Admitted: the request reaches egypay's routes, which answer it as the core does.
    const admitted = await fetch(`${b.url}/egypay/routing/rules`, { headers: { 'x-admin': 'yes' } });
    expect(admitted.status).not.toBe(403);
    const e = b.app.get(Egypay);
    const direct = await e.serve({ method: 'GET', url: '/egypay/routing/rules' });
    if (direct.status === 404) expect(admitted.status).toBe(404);

    // egypay's own gate sees the actor the guard admitted (and nobody without it).
    let seen: string | null | undefined;
    registerRoutingAdmin(async (manager: Egypay, request: HttpRequest, args: string[], ctx) => {
      const gate = manager.routingAdminGate();
      seen = gate === null ? null : await gate({ method: request.method, action: args.join('.'), tenant: '', headers: new Map() }, ctx);
      return { status: seen === null ? 403 : 200, headers: { 'content-type': 'application/json' }, body: JSON.stringify({ actor: seen }) };
    });
    try {
      const through = await fetch(`${b.url}/egypay/routing/rules`, { headers: { 'x-admin': 'yes' } });
      expect(through.status).toBe(200);
      expect(await through.json()).toEqual({ actor: 'alice' });
      const bypass = await e.serve({ method: 'GET', url: '/egypay/routing/rules' });
      expect(bypass.status).toBe(403);
    } finally {
      registerRoutingAdmin(null);
    }
  });

  it('leaves an event a listener failed in the outbox, and egypay:outbox delivers it', async () => {
    const reference = await checkout(b, 4000);
    b.recorded.failSucceeded = 1;
    const body = handWritten(reference, 4000);
    await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(await status(b, reference)).toBe('paid');
    expect(b.recorded.failSucceeded).toBe(0);
    const delivered = () => b.recorded.emitted.filter((e) => (e as { payment?: { reference: string } }).payment?.reference === reference);
    expect(delivered()).toHaveLength(0);

    const lines: string[] = [];
    const out = { write: (text: string) => lines.push(text) };
    const payments = b.app.get(Payments);
    const pending = (await payments.outbox(reference, b.app.get(Egypay).bind())).filter((o) => o.status === 'pending');
    expect(pending.length).toBeGreaterThanOrEqual(1);
    // The outbox keeps second-precision timestamps: let the row age past --older-than 0.
    await new Promise((resolve) => setTimeout(resolve, 1100));
    expect(await runEgypayCommand(b.app, ['egypay:outbox', '--older-than', '0'], out, out)).toBe(0);
    const match = /^central: (\d+) pending, (\d+) delivered/.exec(lines.join(''));
    expect(match).not.toBeNull();
    expect(Number(match![2])).toBeGreaterThanOrEqual(1);
    expect(delivered()).toHaveLength(1);
  });

  it('runs a console command through the application context', async () => {
    const lines: string[] = [];
    const out = { write: (text: string) => lines.push(text) };
    expect(await runEgypayCommand(b.app, ['egypay:outbox', '--older-than', '0'], out, out)).toBe(0);
    expect(lines.join('')).toMatch(/^central: \d+ pending, \d+ delivered/);

    lines.length = 0;
    expect(await runEgypayCommand(b.app, ['egypay:reconcile'], out, out)).toBe(0);
    expect(lines.join('')).toMatch(/^central: \d+ checked/);

    lines.length = 0;
    expect(await runEgypayCommand(b.app, ['egypay:migrate'], out, out)).toBe(0);
    expect(lines.join('')).toBe('0 migrations ran\n');

    lines.length = 0;
    expect(await runEgypayCommand(b.app, ['egypay:nope'], out, out)).toBe(2);
  });
});

describe('egypay-nestjs without rawBody: true (forRoot)', () => {
  let b: Booted;

  beforeAll(async () => {
    b = await boot('root', false);
  });

  afterAll(async () => {
    await close(b);
  });

  it('fails closed when a body parser consumed the body without keeping its bytes', async () => {
    const reference = await checkout(b, 5000);
    const body = handWritten(reference, 5000);
    const response = await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(response.status).toBe(500);
    expect(await response.json()).toEqual({ error: RAW_BODY_MISSING });
    expect(await receipts(b)).toBe(0);
    expect(await status(b, reference)).toBe('pending');
    expect(b.recorded.callback).not.toContain('PaymentSucceeded');
  });

  it('still takes bodies no parser read (the stream is intact)', async () => {
    const reference = await checkout(b, 5000);
    const body = handWritten(reference, 5000);
    const response = await fetch(`${b.url}/egypay/webhooks/fake`, {
      method: 'POST',
      headers: { 'content-type': 'application/x-egypay', [fake.signatureHeader]: sign(body) },
      body,
    });
    expect(response.status).toBe(200);
    expect(await status(b, reference)).toBe('paid');
    expect(b.recorded.callback).toContain('PaymentSucceeded');
  });
});
