/**
 * The controllers mounting egypay's routes under the prefix: webhooks, the single callback URL,
 * the return page, the status lookup and the opt-in routing admin routes. Each request is
 * handed to the core's serve() with its exact body bytes.
 */
import { All, Controller, Get, Inject, Post, Put, Req, Res, type Type, UseGuards } from '@nestjs/common';
import { background } from '@eng-abdelrahman-mostafa/egypay';
import { ADMIN_ACTOR, AdminAction, EgypayAdminGuard } from './admin.js';
import { RAW_BODY_MISSING, type NestRequest, type NestResponse, egypayUrl, errorResponse, queryOf, rawBodyOf, writeResponse } from './http.js';
import { EgypayService, withActor } from './service.js';
import { trimPrefix } from './options.js';

/** Hand req to egypay's routes as the path segments under the prefix. */
export async function forward(service: EgypayService, req: NestRequest, res: NestResponse, segments: Array<string | undefined>): Promise<void> {
  const e = service.egypay;
  let response;
  try {
    const body = await rawBodyOf(req);
    if (body === null) {
      e.log().error(RAW_BODY_MISSING, { path: req.originalUrl ?? req.url ?? '' });
      response = errorResponse(500, RAW_BODY_MISSING);
    } else {
      const actor = (req as { [ADMIN_ACTOR]?: string })[ADMIN_ACTOR];
      const ctx = actor === undefined ? background : withActor(background, actor);
      response = await service.serve(
        {
          method: req.method ?? 'GET',
          url: egypayUrl(trimPrefix(e.config().prefix), segments, queryOf(req)),
          headers: req.headers,
          body,
        },
        ctx,
      );
    }
  } catch (error) {
    e.log().error('egypay could not serve the request', { error: error instanceof Error ? error.message : String(error) });
    response = errorResponse(500, 'internal error');
  }
  writeResponse(res, response);
}

type Params = Record<string, string | undefined>;
const params = (req: NestRequest): Params => req.params ?? {};

/** The controller of egypay's routes mounted at prefix. */
export function createEgypayController(prefix: string): Type<unknown> {
  @Controller(trimPrefix(prefix))
  class EgypayController {
    constructor(@Inject(EgypayService) readonly service: EgypayService) {}

    @All(['webhooks/:driver', 'webhooks/:driver/:tenant'])
    webhook(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      const p = params(req);
      return forward(this.service, req, res, ['webhooks', p.driver, p.tenant]);
    }

    @All(['callback', 'callback/:tenant'])
    callback(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      return forward(this.service, req, res, ['callback', params(req).tenant]);
    }

    @All(['return/:driver', 'return/:driver/:tenant'])
    return(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      const p = params(req);
      return forward(this.service, req, res, ['return', p.driver, p.tenant]);
    }

    @All(['transactions/:reference', 'transactions/:reference/:tenant'])
    status(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      const p = params(req);
      return forward(this.service, req, res, ['transactions', p.reference, p.tenant]);
    }
  }
  return EgypayController;
}

/** The controller of the routing admin routes mounted at prefix (behind {@link EgypayAdminGuard}). */
export function createEgypayAdminController(prefix: string): Type<unknown> {
  @Controller(trimPrefix(prefix) + '/routing')
  @UseGuards(EgypayAdminGuard)
  class EgypayRoutingAdminController {
    constructor(@Inject(EgypayService) readonly service: EgypayService) {}

    @Post(['simulate', 'simulate/:tenant'])
    @AdminAction('simulate')
    simulate(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      return forward(this.service, req, res, ['routing', 'simulate', params(req).tenant]);
    }

    @Post(['validate', 'validate/:tenant'])
    @AdminAction('validate')
    validate(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      return forward(this.service, req, res, ['routing', 'validate', params(req).tenant]);
    }

    @Get(['rules', 'rules/:tenant'])
    @AdminAction('rules.list')
    rules(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      return forward(this.service, req, res, ['routing', 'rules', params(req).tenant]);
    }

    @Put(['rules/:id', 'rules/:id/:tenant'])
    @AdminAction('rules.put')
    put(@Req() req: NestRequest, @Res() res: NestResponse): Promise<void> {
      const p = params(req);
      return forward(this.service, req, res, ['routing', 'rules', p.id, p.tenant]);
    }
  }
  return EgypayRoutingAdminController;
}
