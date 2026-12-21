/** A Nest application using egypay-nestjs, for the end-to-end tests. */
import { Body, Controller, Inject, Injectable, Module, Post, Req, type Type } from '@nestjs/common';
import { EventEmitterModule, OnEvent } from '@nestjs/event-emitter';
import type { Knex } from 'knex';
import { type EgypayEvent, type Payments, StaticTenants, newCheckoutRequest } from '@eng-abdelrahman-mostafa/egypay';
import * as testing from '@eng-abdelrahman-mostafa/egypay/testing';
import { EgypayModule, EgypayService, InjectPayments, type AdminPermission } from '../src/index.js';

/** What a test app recorded. */
export interface Recorded {
  /** Names of the events the options' callback received. */
  callback: string[];
  /** Events the @OnEvent listener received. */
  emitted: EgypayEvent[];
  /** How many of the next PaymentSucceeded events the listener fails. */
  failSucceeded: number;
  /** The admin requests the permission hook saw. */
  admin: Array<{ action: string; tenant: string; method: string }>;
}

export const SETTINGS = Symbol('settings');

/** The tenant of the tests and its own fake driver secret. */
export const TENANT = 'acme';
export const TENANT_SECRET = 'acme-fake-secret';

@Injectable()
class PaymentListener {
  constructor(@Inject('RECORDED') readonly recorded: Recorded) {}

  @OnEvent('egypay.PaymentSucceeded', { suppressErrors: false })
  succeeded(event: EgypayEvent): void {
    if (this.recorded.failSucceeded > 0) {
      this.recorded.failSucceeded--;
      throw new Error('listener down');
    }
    this.recorded.emitted.push(event);
  }
}

@Controller('shop')
class ShopController {
  constructor(
    @InjectPayments() readonly payments: Payments,
    @Inject(EgypayService) readonly egypay: EgypayService,
  ) {}

  @Post('checkout')
  async checkout(@Body() body: { minor: number }, @Req() req: unknown): Promise<Record<string, unknown>> {
    const ctx = await this.egypay.context(req);
    const started = await this.payments.checkout('', newCheckoutRequest({ minor: BigInt(body.minor), currency: 'EGP' }), ctx);
    const frontend = started.frontend();
    return { reference: started.payment.reference, status: started.payment.status, link: frontend.link ?? null };
  }
}

/** The permission hook: header x-admin: yes admits the actor alice. */
export function permission(recorded: Recorded): AdminPermission {
  return (request, context) => {
    recorded.admin.push({ action: request.action, tenant: request.tenant, method: request.method });
    const req = context.switchToHttp().getRequest<{ headers: Record<string, string | undefined> }>();
    return req.headers['x-admin'] === 'yes' ? 'alice' : null;
  };
}

/** An application module on knex: egypay through forRootAsync, events re-emitted to a listener. */
export function asyncAppModule(knex: Knex, recorded: Recorded): Type<unknown> {
  @Module({
    providers: [{ provide: SETTINGS, useValue: { knex } }],
    exports: [SETTINGS],
  })
  class SettingsModule {}

  @Module({
    imports: [
      EventEmitterModule.forRoot(),
      EgypayModule.forRootAsync({
        imports: [SettingsModule],
        inject: [SETTINGS],
        useFactory: (settings: { knex: Knex }) => ({
          config: testing.config({ EGYPAY_ROUTING_ADMIN_ROUTES: 'true' }),
          knex: settings.knex,
          migrate: true,
          logger: false,
          events: (event: EgypayEvent) => {
            recorded.callback.push(event.name);
          },
          adminPermission: permission(recorded),
          tenancy: new StaticTenants({ [TENANT]: { drivers: { fake: { secret: TENANT_SECRET } } } }),
          tenantOf: (request: unknown) => (request as { headers: Record<string, string | undefined> }).headers['x-tenant'],
        }),
      }),
    ],
    controllers: [ShopController],
    providers: [PaymentListener, { provide: 'RECORDED', useValue: recorded }],
  })
  class AppModule {}
  return AppModule;
}

/** An application module through forRoot (the event callback only, no event emitter). */
export function rootAppModule(knex: Knex, recorded: Recorded): Type<unknown> {
  @Module({
    imports: [
      EgypayModule.forRoot({
        config: testing.config(),
        knex,
        migrate: true,
        logger: false,
        events: (event: EgypayEvent) => {
          recorded.callback.push(event.name);
        },
      }),
    ],
    controllers: [ShopController],
  })
  class AppModule {}
  return AppModule;
}

/** Empty recordings. */
export function newRecorded(): Recorded {
  return { callback: [], emitted: [], failSucceeded: 0, admin: [] };
}
