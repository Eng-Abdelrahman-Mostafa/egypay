/** The canned-provider transport the driver vectors run against. */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  TransportError,
  decodeJson,
  encodeJson,
  isObject,
  parseForm,
  type Ctx,
  type JsonObject,
  type OutgoingRequest,
  type Transport,
  type TransportResponse,
} from '../../src/index.js';
import { SPEC, bytesJson, str } from './vectors.js';

interface FakeResponse {
  pattern: RegExp;
  status: number;
  body: Buffer;
  fail?: TransportError;
}

/** `*` matches any run of characters; everything else literally. */
export function pattern(text: string): RegExp {
  const parts = text.split('*').map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  return new RegExp('^' + parts.join('.*') + '$', 's');
}

export class FakeTransport implements Transport {
  private readonly responses: FakeResponse[] = [];
  readonly sent: OutgoingRequest[] = [];

  static fromVector(responses: unknown): FakeTransport {
    const f = new FakeTransport();
    for (const item of Array.isArray(responses) ? responses : []) {
      const r = item as JsonObject;
      let body: Buffer;
      if (typeof r.fixture === 'string') {
        body = Buffer.from(encodeJson(decodeJson(readFileSync(join(SPEC, 'fixtures', r.fixture)))));
      } else {
        body = Buffer.from(encodeJson(r.json ?? null));
      }
      const status = typeof r.status === 'string' ? Number(r.status) : 200;
      f.respond(str(r, 'pattern'), status, body);
    }
    return f;
  }

  respond(p: string, status: number, body: Buffer | string): this {
    this.responses.push({ pattern: pattern(p), status, body: Buffer.from(body) });
    return this;
  }

  fail(p: string, error: TransportError): this {
    this.responses.push({ pattern: pattern(p), status: 0, body: Buffer.alloc(0), fail: error });
    return this;
  }

  async send(_ctx: Ctx, request: OutgoingRequest): Promise<TransportResponse> {
    this.sent.push(request);
    for (const r of this.responses) {
      if (r.pattern.test(request.url)) {
        if (r.fail) throw r.fail;
        return { status: r.status, body: r.body };
      }
    }
    throw new TransportError(`stray request to ${request.url} (no fake answers it)`);
  }
}

const clientHeaders = ['user-agent', 'content-length', 'accept-encoding', 'host'];

/** A sent request in vector form. */
export function sentJson(r: OutgoingRequest): JsonObject {
  const headers: JsonObject = {};
  for (const h of r.headers) {
    const name = h.name.toLowerCase();
    if (!clientHeaders.includes(name)) headers[name] = h.value;
  }
  if (r.contentType) headers['content-type'] = r.contentType;
  const out: JsonObject = { method: r.method, url: r.url, headers };
  if (r.body && r.body.length > 0) {
    const ct = typeof headers['content-type'] === 'string' ? headers['content-type'] : '';
    let json: unknown;
    let isJson: boolean;
    try {
      json = decodeJson(r.body);
      isJson = true;
    } catch {
      isJson = false;
    }
    if (isJson && ct.includes('json')) out.body = { json: json as JsonObject };
    else if (ct.includes('x-www-form-urlencoded')) {
      out.body = { form: parseForm(r.body.toString('utf8')).map((p) => [p.name, p.value]) };
    } else out.body = bytesJson(r.body);
  }
  return out;
}

export { isObject };
