/**
 * Installing egypay in a Node application: the manager on a Knex database, its migrations, an
 * HTTP handler for its routes and its console commands.
 */
import type { IncomingMessage, ServerResponse } from 'node:http';
import type { Knex } from 'knex';
import { type CommandResult, runCommand } from './commands.js';
import { type Config, type Env, fromEnv, osEnv } from './config.js';
import { Database } from './db/database.js';
import type { EventDispatcher } from './events.js';
import { type Ctx, background } from './gateway/ctx.js';
import { Egypay, type Logger } from './manager.js';
import { allMigrations, migrate } from './migrations/index.js';
import { type HttpRequest, type HttpResponse, maxBody, serve } from './routes.js';
import type { TenantResolver } from './scope.js';
import type { JobDispatcher } from './webhook.js';

/** The version of the egypay specification this package implements. */
export const SpecVersion = '1.0.1';

/** How egypay is installed. */
export interface PackageOptions {
  /** The configuration (default: the EGYPAY_* variables of env). */
  config?: Config;
  /** Where the configuration is read from when config is not given (default: process.env). */
  env?: Env;
  /** The application's database. */
  knex?: Knex;
  /** Enables tenants (see Egypay.setTenancy). */
  tenancy?: TenantResolver;
  /** Where egypay's events go. */
  events?: EventDispatcher;
  /** How queued webhook processing is dispatched. */
  queue?: JobDispatcher;
  logger?: Logger;
  /** Adjusts the manager once it is built (extra drivers, a credentials resolver…). */
  configure?: (e: Egypay) => void;
  /**
   * Leave egypay's migrations out of migrate() (with a database per tenant, run
   * tenantMigrations in every tenant database instead). Unless EGYPAY_STORAGE is set, it also
   * selects storage `scoped`.
   */
  withoutMigrations?: boolean;
}

/** An installed egypay: the manager, its migrations, routes and commands. */
export class Package {
  readonly egypay: Egypay;
  readonly #knex: Knex | null;
  readonly #withoutMigrations: boolean;

  constructor(options: PackageOptions = {}) {
    let config = options.config;
    if (config === undefined) {
      const env = options.env ?? osEnv;
      config = fromEnv(env);
      const storage = env('EGYPAY_STORAGE');
      if (options.withoutMigrations === true && (storage === undefined || storage === '')) config.storage = 'scoped';
    }
    const e = new Egypay(config);
    if (options.knex !== undefined) e.setDatabase(new Database(options.knex));
    if (options.events !== undefined) e.setEvents(options.events);
    if (options.queue !== undefined) e.setQueue(options.queue);
    if (options.logger !== undefined) e.setLogger(options.logger);
    if (options.tenancy !== undefined) e.setTenancy(options.tenancy);
    options.configure?.(e);
    this.egypay = e;
    this.#knex = options.knex ?? null;
    this.#withoutMigrations = options.withoutMigrations === true;
  }

  /** Run egypay's migrations on the application's database (nothing with withoutMigrations); how many ran. */
  async migrate(): Promise<number> {
    if (this.#withoutMigrations || this.#knex === null) return 0;
    return migrate(this.#knex, allMigrations());
  }

  /** Serve one request to egypay's routes (404 when EGYPAY_ROUTES=false). */
  serve(request: HttpRequest, ctx: Ctx = background): Promise<HttpResponse> {
    if (!this.egypay.config().routes) {
      return Promise.resolve({ status: 404, headers: { 'content-type': 'application/json' }, body: '{"error":"not found"}' });
    }
    return serve(this.egypay, request, this.egypay.bind(ctx));
  }

  /** A node:http handler for egypay's routes; next (when given) takes paths outside /{prefix}/. */
  handler(next?: (req: IncomingMessage, res: ServerResponse) => void): (req: IncomingMessage, res: ServerResponse) => void {
    const prefix = '/' + this.egypay.config().prefix.replace(/^\/+|\/+$/g, '') + '/';
    return (req, res) => {
      const url = req.url ?? '/';
      if (next !== undefined && !url.startsWith(prefix)) {
        next(req, res);
        return;
      }
      void this.#handle(req, res, url);
    };
  }

  async #handle(req: IncomingMessage, res: ServerResponse, url: string): Promise<void> {
    try {
      const chunks: Buffer[] = [];
      let size = 0;
      for await (const chunk of req) {
        const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk as string);
        size += buffer.length;
        if (size <= maxBody) chunks.push(buffer);
      }
      const response = await this.serve({
        method: req.method ?? 'GET',
        url,
        headers: req.headers,
        body: Buffer.concat(chunks).subarray(0, maxBody),
      });
      res.writeHead(response.status, response.headers);
      res.end(response.body);
    } catch {
      res.writeHead(500, { 'content-type': 'application/json' });
      res.end('{"error":"internal error"}');
    }
  }

  /** Run one of egypay's console commands ("egypay:reconcile --older-than 1"). */
  command(line: string, ctx: Ctx = background): Promise<CommandResult> {
    return runCommand(this.egypay, line, ctx);
  }
}
