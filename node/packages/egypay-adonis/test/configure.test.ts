/** `node ace configure @eng-abdelrahman-mostafa/egypay-adonis` on a fresh application directory. */
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { cliui } from '@adonisjs/core/ace';
import { Codemods } from '@adonisjs/core/ace/codemods';
import { Application } from '@adonisjs/core/app';
import type ConfigureCommand from '@adonisjs/core/commands/configure';
import { afterAll, expect, it } from 'vitest';
import { configure } from '../src/index.js';

const root = mkdtempSync(join(tmpdir(), 'egypay-adonis-configure-'));

afterAll(() => rmSync(root, { recursive: true, force: true }));

it('writes config/egypay.ts and registers the provider and the commands', async () => {
  writeFileSync(
    join(root, 'adonisrc.ts'),
    "import { defineConfig } from '@adonisjs/core/app'\n\nexport default defineConfig({\n  commands: [() => import('@adonisjs/core/commands')],\n  providers: [() => import('@adonisjs/core/providers/app_provider')],\n})\n",
  );
  writeFileSync(join(root, 'tsconfig.json'), JSON.stringify({ compilerOptions: { module: 'NodeNext', target: 'ES2023' } }));
  writeFileSync(join(root, '.env'), 'NODE_ENV=development\n');
  writeFileSync(join(root, 'package.json'), JSON.stringify({ name: 'shop', type: 'module' }));
  const app = new Application(pathToFileURL(root + '/'), { environment: 'console', importer: (path) => import(path) });
  app.rcContents({});
  app.useConfig({});
  await app.init();
  const ui = cliui({ mode: 'raw' });
  const command = { createCodemods: async () => new Codemods(app, ui.logger) } as unknown as ConfigureCommand;

  await configure(command);

  const config = readFileSync(join(root, 'config/egypay.ts'), 'utf8');
  expect(config).toContain("import { defineConfig } from '@eng-abdelrahman-mostafa/egypay-adonis'");
  expect(config).not.toContain('exports(');
  const rc = readFileSync(join(root, 'adonisrc.ts'), 'utf8');
  expect(rc).toContain("import('@eng-abdelrahman-mostafa/egypay-adonis/egypay_provider')");
  expect(rc).toContain("import('@eng-abdelrahman-mostafa/egypay-adonis/commands')");
  expect(readFileSync(join(root, '.env'), 'utf8')).toContain('EGYPAY_DEFAULT=paymob');
});
