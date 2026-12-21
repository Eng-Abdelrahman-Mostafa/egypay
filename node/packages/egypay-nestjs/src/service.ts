/** EgypayService: the manager, request contexts, egypay's routes, commands and migrations. */
import { Inject, Injectable } from '@nestjs/common';
import type { Knex } from 'knex';
import {
  type CommandResult,
  type Ctx,
  Egypay,
  type HttpRequest,
  type HttpResponse,
  type Payments,
  background,
  migrations,
  runCommand,
  withTenant,
} from 'egypay';
import { EGYPAY_KNEX, EGYPAY_OPTIONS, type EgypayModuleOptions } from './options.js';
import { errorResponse } from './http.js';

const actorKey: unique symbol = Symbol.for('egypay-nestjs.actor');

/** ctx carrying the routing admin actor the guard admitted. */
export function withActor(ctx: Ctx, actor: string): Ctx {
  return { ...ctx, [actorKey]: actor } as Ctx;
}

/** The routing admin actor ctx carries (null when none). */
export function actorOf(ctx: Ctx): string | null {
  const actor = (ctx as Ctx & { [actorKey]?: unknown })[actorKey];
  return typeof actor === 'string' && actor !== '' ? actor : null;
}

/** egypay in a Nest application. */
@Injectable()
export class EgypayService {
  constructor(
    @Inject(Egypay) readonly egypay: Egypay,
    @Inject(EGYPAY_OPTIONS) readonly options: EgypayModuleOptions,
    @Inject(EGYPAY_KNEX) readonly knex: Knex | null,
  ) {}

  /** The payment service (on the records of the owner a call's ctx runs as). */
  payments(): Payments {
    return this.egypay.payments();
  }

  /**
   * The context egypay calls take for request: running as the tenant the tenantOf option
   * resolves (central without one), bound to egypay's database.
   */
  async context(request?: unknown, ctx: Ctx = background): Promise<Ctx> {
    let tenant = '';
    if (request !== undefined && this.options.tenantOf !== undefined) {
      tenant = (await this.options.tenantOf(request)) ?? '';
    }
    return this.egypay.bind(withTenant(ctx, tenant));
  }

  /** Serve one request to egypay's routes (404 while the configuration's `routes` is false). */
  serve(request: HttpRequest, ctx: Ctx = background): Promise<HttpResponse> {
    if (!this.egypay.config().routes) return Promise.resolve(errorResponse(404, 'not found'));
    return this.egypay.serve(request, ctx);
  }

  /** Run one of egypay's console commands ("egypay:reconcile --older-than 1"). */
  command(line: string, ctx: Ctx = background): Promise<CommandResult> {
    return runCommand(this.egypay, line, ctx);
  }

  /** Run egypay's migrations on the module's Knex instance; how many ran. */
  async migrate(): Promise<number> {
    if (this.knex === null) throw new Error('egypay has no database: pass `knex` to EgypayModule');
    return migrations.migrate(this.knex, migrations.allMigrations());
  }
}
