/**
 * Handing a Nest request (Express or Fastify) to egypay's routes: the exact body bytes the
 * provider signed, the path rebuilt under egypay's prefix and the query as it was sent.
 */
import type { IncomingMessage } from 'node:http';
import { type HttpResponse, maxBody } from '@eng-abdelrahman-mostafa/egypay';

/** The message a request without its raw body is refused with. */
export const RAW_BODY_MISSING =
  'egypay needs the raw request body: create the application with NestFactory.create(AppModule, { rawBody: true })';

/** The parts of a Nest request egypay reads (Express's request, or Fastify's with `raw`). */
export interface NestRequest {
  method?: string;
  url?: string;
  originalUrl?: string;
  headers: Record<string, string | string[] | undefined>;
  rawBody?: unknown;
  raw?: IncomingMessage;
  params?: Record<string, string | undefined>;
}

/** The parts of a Nest response egypay writes (Express's or Fastify's reply). */
export interface NestResponse {
  status?(code: number): unknown;
  code?(code: number): unknown;
  setHeader?(name: string, value: string): unknown;
  header?(name: string, value: string): unknown;
  send(body: string): unknown;
}

function declaresBody(headers: NestRequest['headers']): boolean {
  if (headers['transfer-encoding'] !== undefined) return true;
  const length = headers['content-length'];
  const text = Array.isArray(length) ? length[0] : length;
  return text !== undefined && text.trim() !== '' && text.trim() !== '0';
}

async function readStream(stream: IncomingMessage): Promise<Buffer> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of stream) {
    const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk as string);
    // Past the limit the rest is drained and dropped; egypay reads at most maxBody bytes.
    if (size < maxBody) chunks.push(buffer);
    size += buffer.length;
  }
  return Buffer.concat(chunks).subarray(0, maxBody);
}

/**
 * The request body as the client sent it: Nest's `rawBody` (rawBody: true), else the unread
 * stream (a content type no body parser took). null when a body parser consumed the body
 * without keeping its bytes: re-serializing the parsed body would break signatures.
 */
export async function rawBodyOf(req: NestRequest): Promise<Buffer | null> {
  if (Buffer.isBuffer(req.rawBody)) return req.rawBody;
  if (req.rawBody instanceof Uint8Array) return Buffer.from(req.rawBody);
  const stream = (req.raw ?? req) as IncomingMessage;
  if (typeof stream.readableDidRead === 'boolean' && !stream.readableDidRead && !stream.readableEnded) {
    return readStream(stream);
  }
  return declaresBody(req.headers) ? null : Buffer.alloc(0);
}

/** The query string of the request URL, verbatim ('' when none). */
export function queryOf(req: NestRequest): string {
  const url = req.originalUrl ?? req.raw?.url ?? req.url ?? '';
  const at = url.indexOf('?');
  return at < 0 ? '' : url.slice(at + 1);
}

/** egypay's path for segments under prefix, with the request's query. */
export function egypayUrl(prefix: string, segments: Array<string | undefined>, query: string): string {
  const path = segments.filter((s): s is string => s !== undefined && s !== '').map((s) => encodeURIComponent(s));
  return '/' + prefix + '/' + path.join('/') + (query === '' ? '' : '?' + query);
}

/** Write an egypay response to a Nest response. */
export function writeResponse(res: NestResponse, response: HttpResponse): void {
  if (typeof res.status === 'function') res.status(response.status);
  else res.code?.(response.status);
  for (const [name, value] of Object.entries(response.headers)) {
    if (typeof res.setHeader === 'function') res.setHeader(name, value);
    else res.header?.(name, value);
  }
  res.send(response.body);
}

/** A JSON error response. */
export function errorResponse(status: number, message: string): HttpResponse {
  return { status, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' }, body: JSON.stringify({ error: message }) };
}
