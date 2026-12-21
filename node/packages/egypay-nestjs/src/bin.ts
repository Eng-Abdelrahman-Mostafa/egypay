#!/usr/bin/env node
/**
 * egypay-nestjs: run egypay's console commands against a Nest application module.
 *
 *   egypay-nestjs --module ./dist/app.module.js[#AppModule] egypay:reconcile --older-than 30
 *
 * The module can also come from EGYPAY_NEST_MODULE. It boots an application context (no HTTP
 * server), runs the command and closes the context.
 */
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { NestFactory } from '@nestjs/core';
import { runEgypayCommand } from './cli.js';

const usage = 'usage: egypay-nestjs --module <file>[#Export] <command> [flags]';

async function main(argv: string[]): Promise<number> {
  let spec = process.env.EGYPAY_NEST_MODULE ?? '';
  const rest: string[] = [];
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]!;
    if (arg === '--module' || arg === '-m') spec = argv[++i] ?? '';
    else if (arg.startsWith('--module=')) spec = arg.slice('--module='.length);
    else rest.push(arg);
  }
  if (spec === '') {
    process.stderr.write(usage + '\n');
    return 2;
  }
  const hash = spec.lastIndexOf('#');
  const file = hash > 0 ? spec.slice(0, hash) : spec;
  const exportName = hash > 0 ? spec.slice(hash + 1) : 'AppModule';
  const loaded = (await import(pathToFileURL(resolve(file)).href)) as Record<string, unknown>;
  const module = loaded[exportName] ?? loaded.default;
  if (typeof module !== 'function') {
    process.stderr.write(`${file} exports no module \`${exportName}\`\n`);
    return 2;
  }
  const app = await NestFactory.createApplicationContext(module as new () => unknown, { logger: ['error', 'warn'] });
  try {
    return await runEgypayCommand(app, rest);
  } finally {
    await app.close();
  }
}

// Exit explicitly (once the output is flushed): the application's database pools would keep
// the process alive.
const exit = (code: number) => process.stdout.write('', () => process.stderr.write('', () => process.exit(code)));
main(process.argv.slice(2)).then(exit, (error: unknown) => {
  process.stderr.write((error instanceof Error ? (error.stack ?? error.message) : String(error)) + '\n');
  exit(1);
});
