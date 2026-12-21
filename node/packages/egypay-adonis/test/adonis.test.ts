/**
 * A real AdonisJS application booted in-process (Ignitor, the core, Lucid and egypay providers,
 * the default bodyparser) on SQLite, listening on an ephemeral port: a checkout through the
 * injected service, a signed webhook verified against its raw bytes, a forged one, the return
 * redirect, the routing admin guard, a Lucid transaction and Ace commands.
 */
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import type { ApplicationService } from '@adonisjs/core/types';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { type Egypay, registerRoutingAdmin, respondJson, jsonError, signature } from 'egypay';
import * as testing from 'egypay/testing';
import { withinLucidTransaction } from '../src/index.js';
import '../src/types.js';
import { type Running, ace as runAce, baseConfig, boot } from './support.js';

const root = mkdtempSync(join(tmpdir(), 'egypay-adonis-'));
let running: Running;
let app: ApplicationService;
let base: string;
let egypay: Egypay;
let succeeded: string[];

async function post(path: string, body: string | Buffer, headers: Record<string, string> = {}) {
  const response = await fetch(base + path, { method: 'POST', body, headers });
  return { status: response.status, text: await response.text() };
}

async function statusOf(reference: string): Promise<string> {
  const response = await fetch(`${base}/egypay/transactions/${reference}`);
  expect(response.status).toBe(200);
  return ((await response.json()) as { status: string }).status;
}

async function checkout(minor: number): Promise<string> {
  const response = await post('/checkout', JSON.stringify({ amount_minor: minor }), { 'content-type': 'application/json' });
  expect(response.status).toBe(200);
  const body = JSON.parse(response.text) as { reference: string; status: string };
  expect(body.status).toBe('pending');
  return body.reference;
}

function signed(body: string): string {
  return signature.hmacSha256Hex(testing.env().EGYPAY_FAKE_SECRET!, Buffer.from(body, 'utf8'));
}

const ace = (name: string, argv: string[] = []) => runAce(app, name, argv);

beforeAll(async () => {
  const config = {
    ...(await baseConfig()),
    database: (await import('./app/config/database.js')).databaseConfig(join(root, 'db.sqlite3')),
    egypay: (await import('./app/config/egypay.js')).default,
  };
  running = await boot(root, (await import('./app/adonisrc.js')).default, config, { EGYPAY_ROUTING_ADMIN_ROUTES: 'true' });
  app = running.app;
  base = running.base;
  egypay = await app.container.make('egypay');
  succeeded = (await import('./app/start/events.js')).succeeded;

  const migrated = await ace('egypay:migrate');
  expect(migrated.exitCode).toBe(0);
});

afterAll(async () => {
  registerRoutingAdmin(null);
  await running?.stop();
  rmSync(root, { recursive: true, force: true });
});

describe('egypay-adonis in an AdonisJS application', () => {
  it('stores egypay on the Lucid connection and serves the container binding', async () => {
    expect(egypay.database()).not.toBeNull();
    expect(egypay.database()!.engine).toBe('sqlite');
    expect(await app.container.make('egypay')).toBe(egypay);
  });

  it('settles a payment from a signed webhook verified against its raw bytes', async () => {
    const reference = await checkout(15000);
    // Odd spacing and key order, a \u escape next to literal Arabic: parsing and serializing
    // again gives different bytes, so only the raw body verifies.
    const body = `{ "status" : "paid",\n  "currency":"EGP", "amount_minor": 15000,\n  "note": "\\u0645\\u062f\\u0641\\u0648\\u0639 مدفوع",\n  "reference": "${reference}", "event_id": "evt_${reference}", "transaction_id": "txn_${reference}" }`;
    expect(JSON.stringify(JSON.parse(body))).not.toBe(body);
    const sig = signed(body);
    const response = await post('/egypay/callback', body, {
      'content-type': 'application/json',
      'x-egypay-fake-signature': sig,
    });
    expect(response.status).toBeLessThan(300);
    expect(await statusOf(reference)).toBe('paid');
    expect(succeeded).toContain(reference);
  });

  it('reads the body itself when the bodyparser left it alone', async () => {
    const reference = await checkout(17500);
    const body = `{"reference":"${reference}",  "status":"paid", "amount_minor":17500, "currency":"EGP", "event_id":"evt_${reference}_octet"}`;
    const sig = signed(body);
    const response = await post('/egypay/webhooks/fake', body, {
      'content-type': 'application/octet-stream',
      'x-egypay-fake-signature': sig,
    });
    expect(response.status).toBeLessThan(300);
    expect(await statusOf(reference)).toBe('paid');
  });

  it('serves routes mounted at another path', async () => {
    const reference = await checkout(12500);
    const body = JSON.stringify({ reference, status: 'paid', amount_minor: 12500, currency: 'EGP', event_id: `evt_${reference}_alt` });
    const response = await post('/shop/pay/webhooks/fake', body, { 'content-type': 'application/json', 'x-egypay-fake-signature': signed(body) });
    expect(response.status).toBeLessThan(300);
    expect(await statusOf(reference)).toBe('paid');
  });

  it('redirects a returning customer to the page of the payment status', async () => {
    const reference = await checkout(11000);
    const response = await fetch(`${base}/egypay/return/fake?reference=${reference}`, { redirect: 'manual' });
    expect(response.status).toBe(303);
    expect(response.headers.get('location')).toBe(`/pending?reference=${reference}&status=pending`);
    expect(await response.text()).toBe('');
  });

  it('rejects a forged webhook and changes nothing', async () => {
    const reference = await checkout(20000);
    const body = JSON.stringify({ status: 'paid', reference, event_id: 'evt_forged', amount_minor: 20000, currency: 'EGP' });
    const forged = signature.hmacSha256Hex('not-the-secret', Buffer.from(body, 'utf8'));
    const response = await post('/egypay/webhooks/fake', body, {
      'content-type': 'application/json',
      'x-egypay-fake-signature': forged,
    });
    expect(response.status).toBeGreaterThanOrEqual(400);
    expect(response.status).toBeLessThan(500);
    expect(await statusOf(reference)).toBe('pending');
    expect(succeeded).not.toContain(reference);
  });

  it('guards the routing admin routes with the authorize hook', async () => {
    // Until the core serves the routing admin routes itself, answer them with a stand-in that
    // reports what the core's admin gate admitted.
    const probe = await egypay.serve({ method: 'GET', url: '/egypay/routing/rules' });
    if (probe.status === 404) {
      registerRoutingAdmin(async (e, request, _args, ctx) => {
        const gate = e.routingAdminGate();
        const actor = gate === null ? null : await gate({ method: request.method, action: 'rules.list', tenant: '', headers: new Map() }, ctx);
        return actor === null ? jsonError(403, 'forbidden') : respondJson(200, JSON.stringify({ actor, rules: [] }));
      });
    }
    const refused = await fetch(`${base}/egypay/routing/rules`);
    expect(refused.status).toBe(403);
    const wrong = await fetch(`${base}/egypay/routing/rules`, { headers: { 'x-admin-token': 'guess' } });
    expect(wrong.status).toBe(403);
    const admitted = await fetch(`${base}/egypay/routing/rules`, { headers: { 'x-admin-token': 'let-me-in' } });
    expect(admitted.status).toBe(200);
    if (probe.status === 404) expect(((await admitted.json()) as { actor: string }).actor).toBe('admin@shop.test');
  });

  it('joins a Lucid transaction and rolls back with it', async () => {
    const reference = await checkout(9000);
    const db = (await app.container.make('lucid.db')) as unknown as {
      transaction<T>(fn: (trx: { getWriteClient(): never }) => Promise<T>): Promise<T>;
    };
    await expect(
      db.transaction(async (trx) => {
        await withinLucidTransaction(egypay, trx, () => egypay.payments().mark(reference, 'paid', 'paid at the counter'));
        throw new Error('roll back');
      }),
    ).rejects.toThrow('roll back');
    expect(await statusOf(reference)).toBe('pending');
    await db.transaction((trx) => withinLucidTransaction(egypay, trx, () => egypay.payments().mark(reference, 'paid', 'paid at the counter')));
    expect(await statusOf(reference)).toBe('paid');
    expect(succeeded).toContain(reference);
  });

  it('runs egypay commands through Ace', async () => {
    const outbox = await ace('egypay:outbox', ['--older-than', '0']);
    expect(outbox.exitCode).toBe(0);
    expect(outbox.logs).toContain('central: 0 pending, 0 delivered');
    const reconcile = await ace('egypay:reconcile', ['--older-than=1', '--limit', '10']);
    expect(reconcile.exitCode).toBe(0);
    expect(reconcile.logs).toMatch(/central: \d+ checked/);
    const retry = await ace('egypay:webhooks:retry');
    expect(retry.exitCode).toBe(0);
  });
});
