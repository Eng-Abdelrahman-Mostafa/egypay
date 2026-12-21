/**
 * An AdonisJS application without Lucid: egypay on a Knex of its own (destroyed when the
 * application terminates), and routing admin routes with no authorize hook (always 403).
 */
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterAll, expect, it } from 'vitest';
import { newCheckoutRequest } from '@eng-abdelrahman-mostafa/egypay';
import { defineConfig } from '../src/index.js';
import '../src/types.js';
import { ace, baseConfig, boot } from './support.js';

const root = mkdtempSync(join(tmpdir(), 'egypay-adonis-knex-'));

afterAll(() => rmSync(root, { recursive: true, force: true }));

it('runs on a Knex of its own and refuses admin routes without an authorize hook', async () => {
  const rc = {
    commands: [() => import('../src/commands/main.js')],
    providers: [() => import('@adonisjs/core/providers/app_provider'), () => import('../src/providers/egypay_provider.js')],
    preloads: [() => import('./app/start/kernel.js')],
  };
  const egypay = defineConfig({
    database: { knex: { client: 'better-sqlite3', connection: { filename: join(root, 'own.sqlite3') }, useNullAsDefault: true } },
    events: false,
  });
  const running = await boot(root, rc, { ...(await baseConfig()), egypay }, { EGYPAY_ROUTING_ADMIN_ROUTES: 'true' });
  let stopped = false;
  try {
    const e = await running.app.container.make('egypay');
    expect(e.database()?.engine).toBe('sqlite');
    expect((await ace(running.app, 'egypay:migrate')).exitCode).toBe(0);
    const started = await e.payments().checkout('', newCheckoutRequest({ minor: 5000n, currency: 'EGP' }));
    const status = await fetch(`${running.base}/egypay/transactions/${started.payment.reference}`);
    expect(((await status.json()) as { status: string }).status).toBe('pending');

    const admin = await fetch(`${running.base}/egypay/routing/rules`, { headers: { 'x-admin-token': 'let-me-in' } });
    expect(admin.status).toBe(403);

    const knex = e.database()!.knex;
    await running.stop();
    stopped = true;
    await expect(knex.raw('select 1')).rejects.toThrow();
  } finally {
    if (!stopped) await running.stop();
  }
});
