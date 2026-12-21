/** The guard of the routing admin routes and the gate that lets its actor through egypay. */
import { type CanActivate, type ExecutionContext, ForbiddenException, Inject, Injectable, NotFoundException, SetMetadata } from '@nestjs/common';
import { Reflector } from '@nestjs/core';
import { type AdminGate, type AdminRequest, Egypay } from '@eng-abdelrahman-mostafa/egypay';
import { EGYPAY_OPTIONS, type EgypayModuleOptions } from './options.js';
import { actorOf } from './service.js';
import type { NestRequest } from './http.js';

/** The metadata key of a routing admin handler's action. */
export const ADMIN_ACTION = 'egypay:admin-action';

/** Marks a handler as the routing admin action (simulate, validate, rules.list, rules.put). */
export const AdminAction = (action: string) => SetMetadata(ADMIN_ACTION, action);

/** Where the guard leaves the actor it admitted on the request. */
export const ADMIN_ACTOR = Symbol.for('egypay-nestjs.admin-actor');

/** The admin request egypay's gate sees for a Nest request. */
export function adminRequest(req: NestRequest, action: string): AdminRequest {
  const headers = new Map<string, string>();
  for (const [name, value] of Object.entries(req.headers)) {
    const first = Array.isArray(value) ? value[0] : value;
    if (first !== undefined) headers.set(name.toLowerCase(), first);
  }
  return { method: (req.method ?? 'GET').toUpperCase(), action, tenant: req.params?.tenant ?? '', headers };
}

/** The gate egypay's routing admin routes consult: the actor the guard admitted, nobody else. */
export const guardedGate: AdminGate = (_request, ctx) => actorOf(ctx);

/**
 * Admits the routing admin routes: 404 unless EGYPAY_ROUTING_ADMIN_ROUTES is on, 403 unless the
 * adminPermission option names an actor.
 */
@Injectable()
export class EgypayAdminGuard implements CanActivate {
  constructor(
    @Inject(Egypay) readonly egypay: Egypay,
    @Inject(EGYPAY_OPTIONS) readonly options: EgypayModuleOptions,
    @Inject(Reflector) readonly reflector: Reflector,
  ) {}

  async canActivate(context: ExecutionContext): Promise<boolean> {
    if (!this.egypay.config().routes || !this.egypay.config().routing.adminRoutes) throw new NotFoundException();
    const permission = this.options.adminPermission;
    if (permission === undefined) throw new ForbiddenException();
    const req = context.switchToHttp().getRequest<NestRequest & { [ADMIN_ACTOR]?: string }>();
    const action = this.reflector.get<string | undefined>(ADMIN_ACTION, context.getHandler()) ?? '';
    const verdict = await permission(adminRequest(req, action), context);
    const actor = verdict === true ? 'admin' : typeof verdict === 'string' && verdict !== '' ? verdict : null;
    if (actor === null) throw new ForbiddenException();
    req[ADMIN_ACTOR] = actor;
    return true;
  }
}
