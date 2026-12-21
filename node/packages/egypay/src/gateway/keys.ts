import type { Ctx } from './ctx.js';
import { errHttp } from './errors.js';

/** Fetches verification keys (PayPal's signing certificate) by URL. */
export interface KeyStore {
  fetch(ctx: Ctx, driver: string, url: string): Promise<Buffer>;
}

/** Keys known in advance (tests). */
export class StaticKeyStore implements KeyStore {
  constructor(private readonly keys: Map<string, Buffer> = new Map()) {}

  set(url: string, bytes: Buffer): this {
    this.keys.set(url, bytes);
    return this;
  }

  async fetch(_ctx: Ctx, driver: string, url: string): Promise<Buffer> {
    const b = this.keys.get(url);
    if (b) return b;
    throw errHttp(driver, 'no key for ' + url, false, false);
  }
}

/**
 * Fetches keys over HTTPS only, caches them (24 h), limits fetches (10 a minute) and sizes
 * (64 KiB), and never follows redirects.
 */
export class HttpKeyStore implements KeyStore {
  private readonly cache = new Map<string, { at: number; bytes: Buffer }>();
  private fetches: number[] = [];

  constructor(
    readonly ttlMs = 24 * 3600 * 1000,
    readonly perMinute = 10,
    readonly timeoutMs = 10_000,
  ) {}

  async fetch(ctx: Ctx, driver: string, url: string): Promise<Buffer> {
    const unavailable = (message: string) => errHttp(driver, message, false, false);
    const cached = this.cache.get(url);
    if (cached && Date.now() - cached.at < this.ttlMs) return cached.bytes;
    if (!url.startsWith('https://')) throw unavailable('key URLs must be https');
    const recent = this.fetches.filter((at) => Date.now() - at < 60_000);
    if (recent.length >= this.perMinute) {
      this.fetches = recent;
      throw unavailable('too many key fetches; retry later');
    }
    this.fetches = [...recent, Date.now()];
    let res: Response;
    try {
      const timeout = AbortSignal.timeout(this.timeoutMs);
      res = await fetch(url, { redirect: 'manual', signal: ctx.signal ? AbortSignal.any([timeout, ctx.signal]) : timeout });
    } catch (error) {
      throw unavailable('fetching the signing certificate failed: ' + (error as Error).message);
    }
    if (res.status < 200 || res.status >= 300) {
      throw unavailable(`fetching the signing certificate answered ${res.status}`);
    }
    const bytes = Buffer.from(await res.arrayBuffer());
    if (bytes.length > 64 * 1024) throw unavailable('the signing certificate is too large');
    this.cache.set(url, { at: Date.now(), bytes });
    return bytes;
  }
}
