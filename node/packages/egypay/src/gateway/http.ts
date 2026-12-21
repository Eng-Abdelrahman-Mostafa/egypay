import { inTransaction } from '../db/context.js';
import type { DriverConfig } from './config.js';
import { type Ctx } from './ctx.js';
import { errFramework, errHttp, errProvider, type EgypayError } from './errors.js';
import { decodeJson, encodeJson } from './json.js';
import { redactText, redactedValue } from './redact.js';
import { encodeForm, type QueryPair } from './form.js';

/** One request header. */
export interface Header {
  name: string;
  value: string;
}

/** A request egypay sends to a provider. */
export interface OutgoingRequest {
  method: string;
  url: string;
  headers: Header[];
  body: Buffer | null;
  contentType: string;
  timeoutMs: number;
}

/** What the transport got back. */
export interface TransportResponse {
  status: number;
  body: Buffer;
}

/** A request that got no answer: refused, DNS, timeout, reset. */
export class TransportError extends Error {
  constructor(
    message: string,
    /** The request timed out. */
    readonly timeout = false,
    /** The connection was established, so the provider may have acted. */
    readonly connected = false,
  ) {
    super(message);
    this.name = 'TransportError';
  }
}

/** Sends provider requests. Replace it in tests (see `testing.FakeTransport`). */
export interface Transport {
  send(ctx: Ctx, request: OutgoingRequest): Promise<TransportResponse>;
}

const neverConnectedCodes = new Set([
  'ECONNREFUSED', 'ENOTFOUND', 'EAI_AGAIN', 'EAI_NONAME', 'EHOSTUNREACH', 'ENETUNREACH',
  'EADDRNOTAVAIL', 'ECONNABORTED_BEFORE_CONNECT',
]);

function errorCode(error: unknown): string | undefined {
  let current: unknown = error;
  for (let i = 0; i < 5 && current; i++) {
    const code = (current as { code?: unknown }).code;
    if (typeof code === 'string') return code;
    current = (current as { cause?: unknown }).cause;
  }
  return undefined;
}

/** The default transport: Node's fetch (undici), with a timeout per request. */
export class FetchTransport implements Transport {
  constructor(private readonly userAgent = 'egypay-node/0.1') {}

  async send(ctx: Ctx, request: OutgoingRequest): Promise<TransportResponse> {
    const headers = new Headers();
    headers.set('user-agent', this.userAgent);
    for (const h of request.headers) headers.append(h.name, h.value);
    if (request.contentType) headers.set('content-type', request.contentType);
    const timeout = AbortSignal.timeout(request.timeoutMs);
    const signal = ctx.signal ? AbortSignal.any([timeout, ctx.signal]) : timeout;
    try {
      const res = await fetch(request.url, {
        method: request.method,
        headers,
        body: request.body ?? undefined,
        signal,
        redirect: 'follow',
      });
      const body = Buffer.from(await res.arrayBuffer());
      return { status: res.status, body };
    } catch (error) {
      const name = (error as { name?: string }).name;
      if (name === 'TimeoutError' || name === 'AbortError') {
        throw new TransportError('operation timed out', true, true);
      }
      const code = errorCode(error);
      const message = (error as Error).message + (code ? ` (${code})` : '');
      if (code === 'UND_ERR_CONNECT_TIMEOUT') throw new TransportError(message, true, true);
      throw new TransportError(message, false, code === undefined ? true : !neverConnectedCodes.has(code));
    }
  }
}

let defaultTransport: Transport = new FetchTransport();

/** Replace the transport used when a call's ctx names none. */
export function setDefaultTransport(transport: Transport): void {
  defaultTransport = transport;
}

/** A provider's answer, decoded as JSON when it is JSON. */
export interface ProviderResponse {
  status: number;
  /** The JSON body, or the text when it isn't JSON. */
  body: unknown;
  text: string;
}

export function successful(response: ProviderResponse): boolean {
  return response.status >= 200 && response.status < 300;
}

/** Pulls a provider's error code and message out of a refusal. */
export type Extract = (body: unknown) => [code: string, message: string];

const sleep = (ms: number, signal?: AbortSignal) =>
  new Promise<void>((resolve, reject) => {
    const timer = setTimeout(resolve, ms);
    signal?.addEventListener('abort', () => {
      clearTimeout(timer);
      reject(signal.reason);
    });
  });

/**
 * A driver's HTTP client: refuses calls inside a database transaction (R52), retries read-only
 * calls on outages, redacts the driver's secrets from errors.
 */
export class Http {
  readonly driver: string;

  constructor(private readonly config: DriverConfig) {
    this.driver = config.name;
  }

  redact(value: unknown): unknown {
    return redactedValue(value, this.config.secretValues());
  }

  postJson(ctx: Ctx, url: string, headers: Header[], body: unknown): Promise<ProviderResponse> {
    return this.send(ctx, 'POST', url, headers, Buffer.from(encodeJson(body)), 'application/json', false);
  }

  postJsonReadOnly(ctx: Ctx, url: string, headers: Header[], body: unknown): Promise<ProviderResponse> {
    return this.send(ctx, 'POST', url, headers, Buffer.from(encodeJson(body)), 'application/json', true);
  }

  postRawJson(ctx: Ctx, url: string, headers: Header[], body: string, readOnly: boolean): Promise<ProviderResponse> {
    return this.send(ctx, 'POST', url, headers, Buffer.from(body, 'utf8'), 'application/json', readOnly);
  }

  putJson(ctx: Ctx, url: string, headers: Header[], body: unknown): Promise<ProviderResponse> {
    return this.send(ctx, 'PUT', url, headers, Buffer.from(encodeJson(body)), 'application/json', false);
  }

  postForm(ctx: Ctx, url: string, headers: Header[], form: QueryPair[]): Promise<ProviderResponse> {
    return this.send(ctx, 'POST', url, headers, Buffer.from(encodeForm(form)), 'application/x-www-form-urlencoded', false);
  }

  get(ctx: Ctx, url: string, headers: Header[], query: QueryPair[] = []): Promise<ProviderResponse> {
    if (query.length > 0) url += (url.includes('?') ? '&' : '?') + encodeForm(query);
    return this.send(ctx, 'GET', url, headers, null, '', true);
  }

  async send(
    ctx: Ctx,
    method: string,
    url: string,
    headers: Header[],
    body: Buffer | null,
    contentType: string,
    readOnly: boolean,
  ): Promise<ProviderResponse> {
    if (inTransaction()) {
      throw errFramework(
        `\`${this.driver}\`: a provider call was made inside a database transaction; call the provider outside it`,
      );
    }
    const timeoutMs = ctx.httpTimeoutMs && ctx.httpTimeoutMs > 0 ? ctx.httpTimeoutMs : 30_000;
    const request: OutgoingRequest = {
      method,
      url,
      headers: [{ name: 'Accept', value: 'application/json' }, ...headers],
      body,
      contentType,
      timeoutMs,
    };
    const transport = ctx.transport ?? defaultTransport;
    const secrets = this.config.secretValues();
    const attempts = readOnly ? 4 : 1;
    let wait = 200;
    let lastErr: EgypayError | undefined;
    for (let attempt = 0; attempt < attempts; attempt++) {
      if (attempt > 0 && !ctx.noRetryWaits) {
        try {
          await sleep(wait, ctx.signal);
        } catch (error) {
          throw errHttp(this.driver, String((error as Error)?.message ?? error), true, true);
        }
        wait *= 2;
      }
      let res: TransportResponse;
      try {
        res = await transport.send(ctx, request);
      } catch (error) {
        const te = error instanceof TransportError ? error : new TransportError(String((error as Error)?.message ?? error), false, true);
        lastErr = errHttp(this.driver, redactText(te.message, secrets), te.timeout, te.connected);
        continue;
      }
      const out = convert(res);
      if (readOnly && out.status >= 500 && attempt + 1 < attempts) {
        lastErr = undefined;
        continue;
      }
      return out;
    }
    throw lastErr ?? errHttp(this.driver, 'no answer', false, true);
  }

  /** The response when it is 2xx, else a provider error. */
  ensure(response: ProviderResponse, extract?: Extract): ProviderResponse {
    if (successful(response)) return response;
    throw this.providerError(response, extract);
  }

  /** A provider error for a refusal. */
  providerError(response: ProviderResponse, extract?: Extract): EgypayError {
    let code = '';
    let message = '';
    if (extract) [code, message] = extract(response.body);
    if (message === '') {
      message = Array.from(response.text).slice(0, 300).join('');
      if (message === '') message = `HTTP ${response.status}`;
    }
    return errProvider(this.driver, response.status, code, redactText(message, this.config.secretValues()));
  }
}

function convert(res: TransportResponse): ProviderResponse {
  const text = res.body.toString('utf8');
  let body: unknown;
  try {
    body = decodeJson(res.body);
  } catch {
    body = text;
  }
  return { status: res.status, body, text };
}
