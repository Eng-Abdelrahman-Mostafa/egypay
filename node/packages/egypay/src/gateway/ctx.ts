import type { Database } from '../db/database.js';
import type { Transport } from './http.js';

/**
 * Per-call context: what the other implementations carry in their request context. Every field
 * is optional; an empty object is the production default.
 */
export interface Ctx {
  /** The HTTP transport provider calls go through (default: fetch). */
  readonly transport?: Transport;
  /** The clock (default: the system clock, or the application clock). */
  readonly clock?: () => Date;
  /** The provider call timeout in milliseconds (default 30 000). */
  readonly httpTimeoutMs?: number;
  /** Skip the waits between retries of read-only calls (tests). */
  readonly noRetryWaits?: boolean;
  /** Cancels provider calls. */
  readonly signal?: AbortSignal;
  /** The database egypay's tables live in for this call (the owner's, under tenancy). */
  readonly db?: Database;
}

export const background: Ctx = Object.freeze({});

let appClock: (() => Date | undefined) | undefined;

/** Install an application clock (frozen time in tests) consulted when a ctx has none. */
export function setAppClock(read: (() => Date | undefined) | undefined): void {
  appClock = read;
}

export function withTransport(ctx: Ctx, transport: Transport): Ctx {
  return { ...ctx, transport };
}

export function withClock(ctx: Ctx, clock: () => Date): Ctx {
  return { ...ctx, clock };
}

export function withTime(ctx: Ctx, at: Date): Ctx {
  const frozen = new Date(at.getTime());
  return withClock(ctx, () => new Date(frozen.getTime()));
}

/** ctx with the database egypay's queries run on. */
export function withDatabase(ctx: Ctx, db: Database | undefined): Ctx {
  return { ...ctx, db };
}

export function withHttpTimeout(ctx: Ctx, ms: number): Ctx {
  return { ...ctx, httpTimeoutMs: ms };
}

export function withoutRetryWaits(ctx: Ctx): Ctx {
  return { ...ctx, noRetryWaits: true };
}

/** The current time for this call. */
export function now(ctx: Ctx = background): Date {
  if (ctx.clock) return ctx.clock();
  if (appClock) {
    const t = appClock();
    if (t) return t;
  }
  return new Date();
}

/** The current time in Unix seconds. */
export function unixNow(ctx: Ctx = background): number {
  return Math.floor(now(ctx).getTime() / 1000);
}
