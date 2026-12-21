/**
 * egypay's routes on the Adonis router: the webhooks, the single callback URL, the return page,
 * the status lookup and (opt-in) the routing admin routes. Every route hands the exact request
 * bytes to egypay, which verifies webhook signatures against them.
 */
import type { IncomingMessage } from 'node:http';
import type { HttpContext, Router } from '@adonisjs/core/http';
import type { MiddlewareFn, ParsedNamedMiddleware } from '@adonisjs/core/types/http';
import { type AdminRequest, type Ctx, type Egypay, type HttpResponse, background, maxBody, withTenant } from 'egypay';
import { type AdminAuthorizer, type RouteOptions, current } from './define_config.js';

const actorKey: unique symbol = Symbol.for('egypay.adonis.actor');

type ActorCtx = Ctx & { readonly [actorKey]?: string };

/** @internal The routing admin actor the adapter admitted for ctx (null when none). */
export function admittedActor(ctx: Ctx): string | null {
  const actor = (ctx as ActorCtx)[actorKey];
  return typeof actor === 'string' && actor !== '' ? actor : null;
}

function withActor(ctx: Ctx, actor: string): Ctx {
  return { ...ctx, [actorKey]: actor } as ActorCtx;
}

/** The Buffer encoding the bodyparser decoded a body of bodyType with (utf8 unless configured otherwise). */
function encodingOf(ctx: HttpContext): BufferEncoding {
  const type = (ctx.request as unknown as { bodyType?: string }).bodyType;
  const section = type === 'json' ? 'json' : type === 'urlencoded' ? 'form' : 'raw';
  const name = (bodyparserEncodings.get(section) ?? 'utf8').toLowerCase();
  return Buffer.isEncoding(name) ? name : 'utf8';
}

/** @internal The bodyparser's configured encodings by parser (set by the provider). */
export const bodyparserEncodings = new Map<string, string>();

/**
 * The request body exactly as received. The bodyparser keeps what it read as `request.raw()`,
 * decoded from the body's bytes (UTF-8 by default): encoded back it is the same bytes for any
 * valid UTF-8 body without a byte order mark. When the bodyparser did not read the body (another
 * content type, no bodyparser), the stream is read here. A body the bodyparser consumed without
 * keeping it (multipart) is empty, so a signature over it fails.
 */
export async function rawBody(ctx: HttpContext): Promise<Buffer> {
  const raw = ctx.request.raw();
  if (raw !== null) return Buffer.from(raw, encodingOf(ctx)).subarray(0, maxBody);
  const req = ctx.request.request as IncomingMessage;
  if (req.readableEnded || req.readableDidRead || req.destroyed) return Buffer.alloc(0);
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req) {
    const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk as string);
    if (size < maxBody) chunks.push(buffer);
    size += buffer.length;
  }
  return Buffer.concat(chunks).subarray(0, maxBody);
}

/**
 * The egypay context of an HTTP request: running as the tenant the configured currentTenant hook
 * names (central without one).
 */
export async function egypayContext(ctx: HttpContext, base: Ctx = background): Promise<Ctx> {
  const hook = current()?.settings.currentTenant;
  if (hook === undefined) return base;
  const tenant = await hook(ctx);
  return withTenant(base, tenant ?? '');
}

async function send(ctx: HttpContext, response: HttpResponse): Promise<void> {
  ctx.response.status(response.status);
  for (const [name, value] of Object.entries(response.headers)) ctx.response.header(name, value);
  ctx.response.send(response.body);
}

/** The path egypay's router expects: /{prefix}/{kind}/{segments}, with the request's query. */
function corePath(prefix: string, kind: string, segments: Array<string | undefined>, url: string): string {
  const parts = ['', prefix, ...kind.split('/'), ...segments.filter((s): s is string => s !== undefined && s !== '').map(encodeURIComponent)];
  const at = url.indexOf('?');
  return parts.join('/') + (at < 0 ? '' : url.slice(at));
}

async function serve(ctx: HttpContext, kind: string, segments: Array<string | undefined>, ectx: Ctx = background): Promise<void> {
  const e: Egypay = await ctx.containerResolver.make('egypay');
  const req = ctx.request.request as IncomingMessage;
  const body = await rawBody(ctx);
  // egypay routes by its own prefix, whatever path the routes are mounted at.
  const prefix = e.config().prefix.replace(/^\/+|\/+$/g, '');
  const response = await e.serve(
    { method: req.method ?? ctx.request.method(), url: corePath(prefix, kind, segments, req.url ?? ''), headers: req.headers, body },
    ectx,
  );
  await send(ctx, response);
}

function headerMap(ctx: HttpContext): Map<string, string> {
  const out = new Map<string, string>();
  for (const [name, value] of Object.entries(ctx.request.headers())) {
    const first = Array.isArray(value) ? value[0] : value;
    if (first !== undefined) out.set(name.toLowerCase(), first);
  }
  return out;
}

function forbidden(ctx: HttpContext): void {
  ctx.response.status(403);
  ctx.response.header('content-type', 'application/json');
  ctx.response.header('cache-control', 'no-store');
  ctx.response.send(JSON.stringify({ error: 'forbidden' }));
}

/** Options of registerEgypayRoutes. */
export interface RegisterOptions extends RouteOptions {
  /**
   * The path the routes are mounted at (default: egypay's configured prefix). The webhook and
   * return URLs egypay sends providers use EGYPAY_PREFIX: mount elsewhere only behind a rewrite.
   */
  prefix?: string;
  /** The route names' prefix (default `egypay`: `egypay.webhook`, `egypay.callback`…). */
  as?: string;
  /** Mount the routing admin routes (default: egypay's EGYPAY_ROUTING_ADMIN_ROUTES). */
  adminRoutes?: boolean;
}

/**
 * Mount egypay's routes on router under /{prefix}: `webhooks/:driver/:tenant?`, the single
 * callback URL `callback/:tenant?`, `return/:driver/:tenant?`, `transactions/:reference/:tenant?`
 * and, when enabled, the routing admin routes behind options.admin.authorize. Keep them outside
 * CSRF protection (exempt the prefix in config/shield.ts).
 */
export function registerEgypayRoutes(router: Router, options: RegisterOptions = {}): void {
  const config = current()?.config;
  const prefix = (options.prefix ?? config?.prefix ?? 'egypay').replace(/^\/+|\/+$/g, '');
  const base = '/' + prefix;
  const as = options.as ?? 'egypay';
  const middleware = options.middleware ?? [];
  const use = <T extends { use(m: MiddlewareFn | ParsedNamedMiddleware): unknown }>(route: T, list: Array<MiddlewareFn | ParsedNamedMiddleware>) => {
    for (const m of list) route.use(m);
    return route;
  };

  use(
    router.any(base + '/webhooks/:driver/:tenant?', (ctx: HttpContext) =>
      serve(ctx, 'webhooks', [ctx.params.driver, ctx.params.tenant]),
    ),
    middleware,
  ).as(as + '.webhook');
  use(
    router.any(base + '/callback/:tenant?', (ctx: HttpContext) => serve(ctx, 'callback', [ctx.params.tenant])),
    middleware,
  ).as(as + '.callback');
  use(
    router.route(base + '/return/:driver/:tenant?', ['GET', 'POST'], (ctx: HttpContext) =>
      serve(ctx, 'return', [ctx.params.driver, ctx.params.tenant]),
    ),
    middleware,
  ).as(as + '.return');
  use(
    router.get(base + '/transactions/:reference/:tenant?', (ctx: HttpContext) =>
      serve(ctx, 'transactions', [ctx.params.reference, ctx.params.tenant]),
    ),
    middleware,
  ).as(as + '.status');

  if (!(options.adminRoutes ?? config?.routing.adminRoutes ?? false)) return;
  const authorize: AdminAuthorizer | undefined = options.admin?.authorize;
  const adminMiddleware = options.admin?.middleware ?? [];
  const admin = (method: string, path: string, action: string, name: string) => {
    const route = router.route(base + '/routing/' + path + '/:tenant?', [method], async (ctx: HttpContext) => {
      const request: AdminRequest = { method, action, tenant: ctx.params.tenant ?? '', headers: headerMap(ctx) };
      const actor = authorize === undefined ? null : await authorize(ctx, request);
      if (typeof actor !== 'string' || actor === '') {
        forbidden(ctx);
        return;
      }
      const segments = path.split('/').slice(1).map((s) => (s.startsWith(':') ? ctx.params[s.slice(1)] : s));
      await serve(ctx, 'routing/' + path.split('/')[0], [...segments, ctx.params.tenant], withActor(background, actor));
    });
    use(route, adminMiddleware).as(name);
  };
  admin('POST', 'simulate', 'simulate', as + '.routing.simulate');
  admin('POST', 'validate', 'validate', as + '.routing.validate');
  admin('GET', 'rules', 'rules.list', as + '.routing.rules');
  admin('PUT', 'rules/:id', 'rules.put', as + '.routing.rules.put');
}
