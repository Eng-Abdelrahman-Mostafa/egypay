/** Port of go/package_test.go: egypay installed in an application (its database, HTTP routes, events, queue and commands). */
import { createServer, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import knexFactory, { type Knex } from 'knex';
import { afterEach, describe, expect, it } from 'vitest';
import { mapEnv } from '../../src/config.js';
import { paidWebhook, signatureHeader, webhook } from '../../src/drivers/fake.js';
import { type EgypayEvent, type EventDispatcher, PaymentSucceeded } from '../../src/events.js';
import { newCheckoutRequest } from '../../src/gateway/checkout.js';
import { type Ctx, background } from '../../src/gateway/ctx.js';
import type { IncomingRequest } from '../../src/gateway/gateway.js';
import { egp } from '../../src/gateway/money.js';
import type { Egypay } from '../../src/manager.js';
import { Package, type PackageOptions } from '../../src/package.js';
import { StaticTenants, type TenantData, withTenant } from '../../src/scope.js';
import * as store from '../../src/store/store.js';
import { env } from '../../src/testing/egypaytest.js';
import type { JobDispatcher, ProcessWebhook } from '../../src/webhook.js';

/** Runs queued webhook processing at once, like Laravel's sync queue connection. */
class SyncQueue implements JobDispatcher {
  e: Egypay | null = null;

  async dispatchWebhook(ctx: Ctx, job: ProcessWebhook): Promise<void> {
    await job.run(this.e!, ctx);
  }
}

/** Counts the PaymentSucceeded events the application's listener received. */
class SuccessListener implements EventDispatcher {
  succeeded = 0;

  dispatch(event: EgypayEvent): void {
    if (event instanceof PaymentSucceeded) this.succeeded++;
  }
}

interface App {
  pkg: Package;
  e: Egypay;
  knex: Knex;
  url: string;
  close: () => Promise<void>;
}

const apps: App[] = [];

afterEach(async () => {
  while (apps.length > 0) await apps.pop()!.close();
});

/** An application on an in-memory SQLite database, migrated, with egypay's routes served over HTTP. */
async function newApp(options: PackageOptions = {}, extraEnv: Record<string, string> = {}): Promise<App> {
  const knex = knexFactory({
    client: 'better-sqlite3',
    connection: { filename: ':memory:', options: { safeIntegers: true } },
    useNullAsDefault: true,
    pool: { min: 1, max: 1 },
  });
  const pkg = new Package({ env: mapEnv({ ...env(), ...extraEnv }), knex, ...options });
  await pkg.migrate();
  const server: Server = createServer(pkg.handler((_req, res) => {
    res.writeHead(404);
    res.end();
  }));
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;
  const app: App = {
    pkg,
    e: pkg.egypay,
    knex,
    url: `http://127.0.0.1:${port}`,
    close: async () => {
      await new Promise<void>((resolve) => server.close(() => resolve()));
      await knex.destroy();
    },
  };
  apps.push(app);
  return app;
}

async function postSigned(app: App, path: string, request: IncomingRequest): Promise<void> {
  const response = await fetch(app.url + path, {
    method: 'POST',
    headers: { 'content-type': 'application/json', [signatureHeader]: request.header(signatureHeader) ?? '' },
    body: request.body,
  });
  expect(response.status).toBe(200);
}

function tenantData(secret: string): TenantData {
  return { default: 'fake', drivers: { fake: { secret } } };
}

describe('package', () => {
  it('runs tenants, returns, listeners and the queue', async () => {
    const listener = new SuccessListener();
    const queue = new SyncQueue();
    const app = await newApp(
      { tenancy: new StaticTenants({ acme: tenantData('acme-secret') }), events: listener, queue, configure: (e) => (queue.e = e) },
      { EGYPAY_WEBHOOK_QUEUE: 'true' },
    );
    const ctx = background;
    const e = app.e;
    const provider = e.fake('fake');
    expect(e.config().webhook.queue, 'EGYPAY_WEBHOOK_QUEUE was not read').toBe(true);

    // A tenant's webhook on the raw route with the optional tenant segment, processed through the
    // (sync) queue, reaching the application's listener.
    const acme = withTenant(ctx, 'acme');
    const started = await e.payments().checkout('', newCheckoutRequest(egp(4100)), acme);
    const reference = started.payment.reference;
    const payload = { event_id: 'evt_' + reference, reference, status: 'paid', amount_minor: 4100, currency: 'EGP' };
    await postSigned(app, '/egypay/webhooks/fake/acme', webhook('acme-secret', payload));
    expect((await e.payments().findOrFail(reference, acme)).status).toBe('paid');
    expect(listener.succeeded).toBe(1);
    const nobody = await fetch(app.url + '/egypay/webhooks/fake/nobody', { method: 'POST', headers: { 'content-type': 'application/json' }, body: '{}' });
    expect(nobody.status).toBe(404);

    // The return page inquires and redirects.
    const central = await e.payments().checkout('', newCheckoutRequest(egp(900)), ctx);
    provider.setStatus(central.payment.reference, 'paid');
    const response = await fetch(app.url + '/egypay/return/fake?reference=' + central.payment.reference, { redirect: 'manual' });
    expect(response.status).toBe(303);
    expect(response.headers.get('location')).toBe('/paid?reference=' + central.payment.reference + '&status=paid');
    expect(listener.succeeded).toBe(2);
  });

  it('installs routes, commands and migrations', async () => {
    const app = await newApp();
    const ctx = background;
    const e = app.e;
    e.fake('fake');
    const started = await e.payments().checkout('', newCheckoutRequest(egp(7000)), ctx);
    const reference = started.payment.reference;
    expect(started.checkout.provider).toBe('fake');
    await postSigned(app, '/egypay/webhooks/fake', paidWebhook(reference, egp(7000)));
    expect((await e.payments().findOrFail(reference, ctx)).status).toBe('paid');
    const status = await fetch(app.url + '/egypay/transactions/' + reference, { headers: { accept: 'application/json' } });
    expect(status.status).toBe(200);
    const receipts = (await app.knex(store.Receipts).count({ n: '*' }).first()) as { n: unknown };
    expect(Number(receipts.n)).toBe(1);
    const expectCommand = async (line: string, contains: string) => {
      const result = await app.pkg.command(line, ctx);
      expect(result.exitCode, result.output).toBe(0);
      expect(result.output).toContain(contains);
    };
    await expectCommand('egypay:drivers', 'fake');
    await expectCommand('egypay:reconcile --older-than 1', 'central: 0 checked');
    await expectCommand('egypay:outbox', 'central: 0 pending');
    await expectCommand('egypay:webhooks:retry', 'central: 0 retried');
  });
});
