/** Boots a real AdonisJS application in-process and listens on an ephemeral port. */
import type { AddressInfo } from 'node:net';
import { createServer, type Server } from 'node:http';
import { pathToFileURL } from 'node:url';
import { Ignitor } from '@adonisjs/core';
import type { ApplicationService } from '@adonisjs/core/types';
import * as testing from '@eng-abdelrahman-mostafa/egypay/testing';

/** A running application. */
export interface Running {
  app: ApplicationService;
  /** http://127.0.0.1:{port} */
  base: string;
  /** Stop listening and terminate the application. */
  stop(): Promise<void>;
}

/** The application's common config files. */
export async function baseConfig(): Promise<Record<string, unknown>> {
  return {
    app: await import('./app/config/app.js'),
    bodyparser: (await import('./app/config/bodyparser.js')).default,
    logger: (await import('./app/config/logger.js')).default,
    encryption: (await import('./app/config/encryption.js')).default,
  };
}

/** Boot an application at root with rc and config, egypay's test environment and extra variables. */
export async function boot(
  root: string,
  rc: Parameters<ApplicationService['rcContents']>[0],
  config: Record<string, unknown>,
  env: Record<string, string> = {},
): Promise<Running> {
  Object.assign(process.env, testing.env(), { NODE_ENV: 'test', PORT: '0', HOST: '127.0.0.1' }, env);
  const ignitor = new Ignitor(pathToFileURL(root + '/'), { importer: (path) => import(path) });
  const app = ignitor.createApp('web');
  app.rcContents(rc);
  app.useConfig(config);
  await app.init();
  await app.boot();
  let server: Server | null = null;
  let close: () => Promise<void> = async () => {};
  await app.start(async () => {
    const utils = await app.container.make('testUtils');
    close = await utils.httpServer().start((handler) => {
      server = createServer(handler);
      return server;
    });
  });
  const port = ((server as Server | null)!.address() as AddressInfo).port;
  return {
    app,
    base: `http://127.0.0.1:${port}`,
    async stop() {
      await close();
      await app.terminate();
    },
  };
}

/** Run an Ace command in app: its exit code and what it logged. */
export async function ace(app: ApplicationService, name: string, argv: string[] = []): Promise<{ exitCode: number | undefined; logs: string }> {
  const kernel = await app.container.make('ace');
  kernel.ui.switchMode('raw');
  const command = await kernel.exec(name, argv);
  const logs = kernel.ui.logger.getLogs().map((l: { message: string }) => l.message).join('\n');
  kernel.ui.logger.flushLogs();
  if (command.error) throw command.error;
  return { exitCode: command.exitCode, logs };
}
