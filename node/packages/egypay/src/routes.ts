// Remaining port: the routing admin routes (routing_admin.go) plug in through
// registerRoutingAdmin; until then /{prefix}/routing/* answers 404.
/**
 * egypay's HTTP routes under /{prefix}: webhooks, the shared callback, the return page and (when
 * enabled) the status lookup. They take the raw body: webhooks need the exact bytes the provider
 * signed.
 */
import { type Ctx, background } from './gateway/ctx.js';
import { EgypayError } from './gateway/errors.js';
import { parseForm } from './gateway/form.js';
import { IncomingRequest } from './gateway/gateway.js';
import { encodeJson } from './gateway/json.js';
import { isPaid, isUnsuccessful } from './gateway/status.js';
import type { Egypay } from './manager.js';
import type { Payments } from './payments.js';
import { ScopeCentral, tenantScope, withTenant } from './scope.js';
import * as store from './store/store.js';

/** The largest webhook or return body egypay reads. */
export const maxBody = 1 << 20;

/** An HTTP request to egypay's routes. */
export interface HttpRequest {
  method: string;
  /** The path with its query (`/payments/webhooks/fake?x=1`). */
  url: string;
  /** Header values by name (any case). */
  headers?: Record<string, string | string[] | undefined> | Map<string, string>;
  body?: Uint8Array | string;
}

/** An HTTP response from egypay's routes. */
export interface HttpResponse {
  status: number;
  /** Header values by lower-cased name. */
  headers: Record<string, string>;
  body: string;
}

/** Serves the routing admin routes (/{prefix}/routing/...): args are the path segments after `routing`. */
export type RoutingAdminServer = (e: Egypay, request: HttpRequest, args: string[], ctx: Ctx) => Promise<HttpResponse>;

let routingAdmin: RoutingAdminServer | null = null;

/** @internal Plug in the routing admin routes. */
export function registerRoutingAdmin(server: RoutingAdminServer | null): void {
  routingAdmin = server;
}

/** A JSON response. */
export function respondJson(status: number, body: string): HttpResponse {
  return { status, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' }, body };
}

/** A JSON error response: {"error": message}. */
export function jsonError(status: number, message: string): HttpResponse {
  return respondJson(status, JSON.stringify({ error: message }));
}

function statusOf(error: unknown): number {
  return error instanceof EgypayError ? error.webhookStatus() : 500;
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

function unescapeSegment(s: string): string {
  try {
    return decodeURIComponent(s);
  } catch {
    return s;
  }
}

/** The paths egypay's routes take, for frameworks that register each one (`{tenant?}` optional). */
export function routePaths(e: Egypay): Array<{ method: string; path: string }> {
  const prefix = '/' + e.config().prefix.replace(/^\/+|\/+$/g, '');
  const out = [
    { method: '*', path: prefix + '/webhooks/{driver}/{tenant?}' },
    { method: '*', path: prefix + '/callback/{tenant?}' },
    { method: '*', path: prefix + '/return/{driver}/{tenant?}' },
    { method: 'GET', path: prefix + '/transactions/{reference}/{tenant?}' },
  ];
  if (e.config().routing.adminRoutes) {
    out.push(
      { method: 'POST', path: prefix + '/routing/simulate/{tenant?}' },
      { method: 'POST', path: prefix + '/routing/validate/{tenant?}' },
      { method: 'GET', path: prefix + '/routing/rules/{tenant?}' },
      { method: 'PUT', path: prefix + '/routing/rules/{id}/{tenant?}' },
    );
  }
  return out;
}

/** Serve egypay's routes (paths under /{prefix}/). */
export async function serve(e: Egypay, r: HttpRequest, ctx: Ctx = background): Promise<HttpResponse> {
  const prefix = '/' + e.config().prefix.replace(/^\/+|\/+$/g, '') + '/';
  const [path] = splitUrl(r.url);
  if (!path.startsWith(prefix)) return jsonError(404, 'not found');
  const rest = path.slice(prefix.length);
  const segments = rest.replace(/^\/+|\/+$/g, '').split('/').map(unescapeSegment);
  const kind = segments[0]!;
  const args = segments.slice(1);
  if (kind === 'routing') {
    if (routingAdmin === null) return jsonError(404, 'not found');
    return routingAdmin(e, r, args, ctx);
  }
  const need = kind === 'callback' ? 0 : 1;
  if (args.length < need || args.length > need + 1 || (need === 1 && args[0] === '')) return jsonError(404, 'not found');
  const tenant = args.length === need + 1 ? args[need]! : '';
  const entered = await enter(e, ctx, tenant);
  if ('status' in entered) return entered;
  const [tctx, payments] = entered;
  switch (kind) {
    case 'webhooks':
    case 'callback': {
      const request = incoming(r);
      const response =
        kind === 'callback' ? await payments.handleAnyWebhook(request, tctx) : await payments.handleWebhook(args[0]!, request, tctx);
      return { status: response.status, headers: { 'content-type': response.contentType, 'cache-control': 'no-store' }, body: response.body };
    }
    case 'return': {
      const method = r.method.toUpperCase();
      if (method !== 'GET' && method !== 'POST') return jsonError(405, 'method not allowed');
      let target: string;
      try {
        target = await resolveReturn(payments, args[0]!, incoming(r), tctx);
      } catch (error) {
        return jsonError(statusOf(error), 'return could not be handled');
      }
      return { status: 303, headers: { location: target, 'cache-control': 'no-store' }, body: '' };
    }
    case 'transactions': {
      const method = r.method.toUpperCase();
      if (method !== 'GET' && method !== 'HEAD') return jsonError(405, 'method not allowed');
      if (!e.config().statusRoute) return jsonError(404, 'not found');
      let payment;
      try {
        payment = await payments.find(args[0]!, tctx);
      } catch (error) {
        e.log().error('egypay status lookup failed', { error: messageOf(error) });
        return jsonError(500, 'status lookup failed');
      }
      if (payment === null) return jsonError(404, 'not found');
      return respondJson(200, encodeJson(store.frontend(payment)));
    }
  }
  return jsonError(404, 'not found');
}

/**
 * Resolve the URL's tenant segment: none is the central application; a tenant needs tenancy and
 * a known tenant (404 otherwise).
 */
async function enter(e: Egypay, ctx: Ctx, tenant: string): Promise<[Ctx, Payments] | HttpResponse> {
  if (tenant === '') return [withTenant(ctx, ''), e.payments().scope(ScopeCentral)];
  const tenants = e.tenancy();
  if (tenants === null) return jsonError(404, 'unknown tenant');
  let found;
  try {
    found = await tenants.tenant(ctx, tenant);
  } catch (error) {
    e.log().error('egypay could not enter the tenant', { tenant, error: messageOf(error) });
    return jsonError(500, 'tenant could not be entered');
  }
  if (found === undefined) return jsonError(404, 'unknown tenant');
  return [withTenant(ctx, tenant), e.payments().scope(tenantScope(tenant))];
}

function splitUrl(url: string): [string, string] {
  const at = url.indexOf('?');
  return at < 0 ? [url, ''] : [url.slice(0, at), url.slice(at + 1)];
}

/** The provider-facing view of an HTTP request: method, lower-cased headers, the query in order and the raw body. */
export function incoming(r: HttpRequest): IncomingRequest {
  const body = r.body === undefined ? Buffer.alloc(0) : typeof r.body === 'string' ? Buffer.from(r.body, 'utf8') : Buffer.from(r.body);
  const request = new IncomingRequest(r.method.toUpperCase(), body.subarray(0, maxBody));
  const headers = r.headers instanceof Map ? r.headers.entries() : Object.entries(r.headers ?? {});
  for (const [name, value] of headers) {
    const first = Array.isArray(value) ? value[0] : value;
    if (first !== undefined) request.headers.set(name.toLowerCase(), first);
  }
  request.query = parseForm(splitUrl(r.url)[1]);
  return request;
}

/** A return page with the payment's reference (when known) and status. */
export function pageUrl(base: string, reference: string, status: string): string {
  const escape = (s: string) => encodeURIComponent(s).replace(/%20/g, '+').replace(/[!'()*]/g, (c) => '%' + c.charCodeAt(0).toString(16).toUpperCase());
  const parts: string[] = [];
  if (reference !== '') parts.push('reference=' + escape(reference));
  parts.push('status=' + escape(status));
  return base + (base.includes('?') ? '&' : '?') + parts.join('&');
}

/**
 * Handle a customer coming back from provider's page: verify the return, inquire the payment
 * (the query is never trusted to settle it) and pick the success, failure or pending page.
 */
export async function resolveReturn(p: Payments, provider: string, request: IncomingRequest, ctx: Ctx = background): Promise<string> {
  const owner = p.owner(ctx);
  const e = p.egypay();
  const pages = e.config().returns;
  const driver = await p.driverFor(owner, provider, ctx);
  let outcome;
  try {
    outcome = await driver.verifyReturn(request, ctx);
  } catch (error) {
    e.log().warn('egypay return failed verification', { provider, error: messageOf(error) });
    return pageUrl(pages.pendingUrl, '', 'unverified');
  }
  const payment = await store.findForProvider(p.in(ctx, owner), owner, provider, outcome.reference, outcome.provider_reference, null);
  if (payment === null) return pageUrl(pages.pendingUrl, '', 'unknown');
  let status = payment.status;
  try {
    const result = await p.syncPayment(ctx, payment);
    if (result.payment !== null) status = result.payment.status;
  } catch (error) {
    e.log().warn('egypay return inquiry failed', { provider, reference: payment.reference, error: messageOf(error) });
  }
  let page = pages.pendingUrl;
  if (isPaid(status) || status === 'authorized') page = pages.successUrl;
  else if (isUnsuccessful(status)) page = pages.failureUrl;
  return pageUrl(page, payment.reference, status);
}
