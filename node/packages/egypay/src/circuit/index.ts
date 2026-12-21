/**
 * The per-(owner, gateway) circuit breaker: threshold consecutive outages (transport failures
 * and server errors, {@link EgypayError.isOutage}) open the circuit for the cooldown; while open
 * the gateway is skipped without a request. After the cooldown one request is let through (half
 * open); a success closes the circuit, a failure opens it again. A refusal (bad request,
 * declined) says nothing about the gateway's health and resets the count.
 *
 * The state lives in a {@link CircuitStore}: this process by default, or a shared cache. The time
 * comes from `now(ctx)`, so a test (or a conformance vector) can freeze or move it.
 */
import { now, type Ctx } from '../gateway/ctx.js';
import { asError } from '../gateway/errors.js';

/** The consecutive outages of one (owner, gateway) and, while open, when the circuit half-opens. */
export interface CircuitState {
  failures: number;
  /** Epoch milliseconds; null while closed. */
  open_until: number | null;
}

/**
 * Where a breaker keeps its state, per owner ('' central, a tenant id) and gateway. A cache- or
 * database-backed store may answer with promises.
 */
export interface CircuitStore {
  get(owner: string, gateway: string): Promise<CircuitState | null> | CircuitState | null;
  put(owner: string, gateway: string, state: CircuitState): Promise<void> | void;
  forget(owner: string, gateway: string): Promise<void> | void;
  clear(): Promise<void> | void;
}

/** Circuit state in this process. */
export class MemoryCircuitStore implements CircuitStore {
  readonly #states = new Map<string, CircuitState>();

  #key(owner: string, gateway: string): string {
    return JSON.stringify([owner, gateway]);
  }

  get(owner: string, gateway: string): CircuitState | null {
    const s = this.#states.get(this.#key(owner, gateway));
    return s ? { ...s } : null;
  }

  put(owner: string, gateway: string, state: CircuitState): void {
    this.#states.set(this.#key(owner, gateway), { ...state });
  }

  forget(owner: string, gateway: string): void {
    this.#states.delete(this.#key(owner, gateway));
  }

  clear(): void {
    this.#states.clear();
  }
}

const U32_MAX = 2 ** 32 - 1;

/** A circuit breaker; the zero threshold disables it. */
export class Breaker {
  readonly #threshold: number;
  readonly #cooldownMs: number;
  readonly #store: CircuitStore;
  readonly #pending = new Map<string, Promise<unknown>>();

  /**
   * A breaker that opens after threshold consecutive outages for cooldownMs milliseconds;
   * threshold 0 disables it. The state lives in store (default: this process).
   */
  constructor(threshold: number, cooldownMs: number, store: CircuitStore = new MemoryCircuitStore()) {
    this.#threshold = threshold;
    this.#cooldownMs = cooldownMs;
    this.#store = store;
  }

  /** The number of consecutive outages that opens a circuit. */
  threshold(): number {
    return this.#threshold;
  }

  /** How long a circuit stays open, in milliseconds. */
  cooldownMs(): number {
    return this.#cooldownMs;
  }

  /** Run f after the earlier operations on (owner, gateway): each transition is atomic in this process. */
  #serial<T>(owner: string, gateway: string, f: () => Promise<T>): Promise<T> {
    const key = JSON.stringify([owner, gateway]);
    const previous = this.#pending.get(key) ?? Promise.resolve();
    const run = previous.then(f, f);
    const settled = run.then(
      () => undefined,
      () => undefined,
    );
    this.#pending.set(key, settled);
    void settled.then(() => {
      if (this.#pending.get(key) === settled) this.#pending.delete(key);
    });
    return run;
  }

  /**
   * Whether gateway of owner (a tenant id key, '' = central) may be called now. The first call
   * after the cooldown half-opens the circuit: it is let through, and its recorded outcome
   * decides.
   */
  async isClosed(ctx: Ctx, owner: string, gateway: string): Promise<boolean> {
    if (this.#threshold === 0) return true;
    return this.#serial(owner, gateway, () => this.#isClosed(ctx, owner, gateway));
  }

  async #isClosed(ctx: Ctx, owner: string, gateway: string): Promise<boolean> {
    const s = await this.#store.get(owner, gateway);
    if (s === null || s.open_until === null) return true;
    if (now(ctx).getTime() < s.open_until) return false;
    // Half open: let one request through; its outcome decides.
    await this.#store.put(owner, gateway, { failures: this.#threshold - 1, open_until: null });
    return true;
  }

  /** Record the outcome of a call: null (or undefined) is a success. */
  async record(ctx: Ctx, owner: string, gateway: string, outcome: unknown): Promise<void> {
    if (this.#threshold === 0) return;
    return this.#serial(owner, gateway, () => this.#record(ctx, owner, gateway, outcome));
  }

  async #record(ctx: Ctx, owner: string, gateway: string, outcome: unknown): Promise<void> {
    if (outcome === null || outcome === undefined || !asError(outcome).isOutage()) {
      // A success closes it; a refusal says nothing about the gateway's health.
      await this.#store.forget(owner, gateway);
      return;
    }
    const s = (await this.#store.get(owner, gateway)) ?? { failures: 0, open_until: null };
    const failures = s.failures < U32_MAX ? s.failures + 1 : s.failures;
    let openUntil = s.open_until;
    if (failures >= this.#threshold) {
      openUntil = now(ctx).getTime() + this.#cooldownMs;
      console.warn(`egypay opened the gateway's circuit (gateway ${gateway}, owner ${owner === '' ? 'central' : owner})`);
    }
    await this.#store.put(owner, gateway, { failures, open_until: openUntil });
  }

  /** Close every circuit (tests, an operator override). */
  async reset(): Promise<void> {
    await this.#store.clear();
  }
}
