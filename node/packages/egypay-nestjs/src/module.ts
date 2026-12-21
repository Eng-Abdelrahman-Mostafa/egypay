/** EgypayModule: forRoot / forRootAsync. */
import { type DynamicModule, Inject, Module, type Provider } from '@nestjs/common';
import { ModuleRef } from '@nestjs/core';
import type { Knex } from 'knex';
import { Database, Egypay, Payments, migrations } from '@eng-abdelrahman-mostafa/egypay';
import { EgypayAdminGuard, guardedGate } from './admin.js';
import { createEgypayAdminController, createEgypayController } from './controller.js';
import { NestEventDispatcher, nestLogger } from './events.js';
import {
  EGYPAY,
  EGYPAY_KNEX,
  EGYPAY_MODULE_SETTINGS,
  EGYPAY_OPTIONS,
  type EgypayAsyncOptions,
  type EgypayModuleOptions,
  type EgypayModuleSettings,
  type EgypayRootOptions,
  resolveConfig,
  trimPrefix,
} from './options.js';
import { EgypayService } from './service.js';

/** The manager options describe, on knex, with its events, logger, tenancy and admin gate. */
export async function createEgypay(
  options: EgypayModuleOptions,
  knex: Knex | null,
  moduleRef: ModuleRef | null,
  mountedPrefix: string | null = null,
): Promise<Egypay> {
  const config = resolveConfig(options);
  if (mountedPrefix !== null && trimPrefix(config.prefix) !== trimPrefix(mountedPrefix)) {
    throw new Error(
      `egypay's routes are mounted at /${trimPrefix(mountedPrefix)} but its configuration's prefix is ` +
        `\`${trimPrefix(config.prefix)}\`: pass prefix: '${trimPrefix(config.prefix)}' to EgypayModule.forRootAsync`,
    );
  }
  const e = new Egypay(config);
  if (knex !== null) e.setDatabase(new Database(knex));
  e.setEvents(new NestEventDispatcher(options, moduleRef));
  e.setLogger(options.logger === false ? null : (options.logger ?? nestLogger()));
  if (options.queue !== undefined) e.setQueue(options.queue);
  if (options.tenancy !== undefined) e.setTenancy(options.tenancy);
  if (options.credentials !== undefined) e.resolveCredentialsWith(options.credentials);
  if (options.adminPermission !== undefined) e.setRoutingAdminGate(guardedGate);
  await options.configure?.(e);
  if (options.migrate === true && knex !== null) await migrations.migrate(knex, migrations.allMigrations());
  return e;
}

async function resolveKnex(options: EgypayModuleOptions): Promise<Knex | null> {
  const knex = options.knex;
  if (knex === undefined) return null;
  // A Knex instance is itself a function: tell it from a factory by its query builder methods.
  if (typeof (knex as Knex).raw === 'function' && typeof (knex as Knex).transaction === 'function') return knex as Knex;
  return (knex as () => Knex | Promise<Knex>)();
}

function providers(options: Provider, settings: EgypayModuleSettings, prefix: string): Provider[] {
  return [
    options,
    { provide: EGYPAY_MODULE_SETTINGS, useValue: { ...settings, prefix } },
    { provide: EGYPAY_KNEX, useFactory: resolveKnex, inject: [EGYPAY_OPTIONS] },
    {
      provide: Egypay,
      useFactory: (o: EgypayModuleOptions, knex: Knex | null, moduleRef: ModuleRef) => createEgypay(o, knex, moduleRef, prefix),
      inject: [EGYPAY_OPTIONS, EGYPAY_KNEX, ModuleRef],
    },
    { provide: EGYPAY, useExisting: Egypay },
    { provide: Payments, useFactory: (e: Egypay) => e.payments(), inject: [Egypay] },
    EgypayService,
    EgypayAdminGuard,
  ];
}

const exported = [Egypay, EGYPAY, Payments, EgypayService, EGYPAY_OPTIONS, EGYPAY_KNEX, EgypayAdminGuard];

/**
 * egypay in a Nest application: the manager (`Egypay`, `@InjectEgypay()`), `Payments`,
 * `EgypayService` and, unless routes is false, the controllers of egypay's routes.
 */
@Module({})
export class EgypayModule {
  /** egypay with options known now. */
  static forRoot(options: EgypayRootOptions = {}): DynamicModule {
    const { global, routes, prefix: mountAt, ...rest } = options;
    const config = resolveConfig(rest);
    // The configuration is not in use yet: an explicit prefix moves its routes and URLs.
    if (mountAt !== undefined) config.prefix = trimPrefix(mountAt);
    const settings: EgypayModuleSettings = { global, routes };
    const prefix = trimPrefix(config.prefix);
    const mount = routes !== false && config.routes;
    return {
      module: EgypayModule,
      global: global === true,
      controllers: mount ? [createEgypayController(prefix), createEgypayAdminController(prefix)] : [],
      providers: providers({ provide: EGYPAY_OPTIONS, useValue: { ...rest, config } }, settings, prefix),
      exports: exported,
    };
  }

  /** egypay with options built from other providers. */
  static forRootAsync(options: EgypayAsyncOptions): DynamicModule {
    const settings: EgypayModuleSettings = { global: options.global, routes: options.routes };
    const prefix = trimPrefix(options.prefix ?? 'egypay');
    const mount = options.routes !== false;
    return {
      module: EgypayModule,
      global: options.global === true,
      imports: options.imports ?? [],
      controllers: mount ? [createEgypayController(prefix), createEgypayAdminController(prefix)] : [],
      providers: providers(
        {
          provide: EGYPAY_OPTIONS,
          useFactory: async (...args: unknown[]) => {
            const resolved = await options.useFactory(...args);
            return { ...resolved, config: resolveConfig(resolved) };
          },
          inject: options.inject ?? [],
        },
        settings,
        prefix,
      ),
      exports: exported,
    };
  }
}

/** Inject the {@link Egypay} manager. */
export const InjectEgypay = (): PropertyDecorator & ParameterDecorator => Inject(Egypay);

/** Inject egypay's {@link Payments} service. */
export const InjectPayments = (): PropertyDecorator & ParameterDecorator => Inject(Payments);
