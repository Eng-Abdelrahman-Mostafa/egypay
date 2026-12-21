import { errConfig, errNotConfigured } from './errors.js';

export type Mode = 'sandbox' | 'live';

/** Parse a mode: sandbox|test|staging or live|production|prod. */
export function parseMode(value: string): Mode {
  const v = value.trim().toLowerCase();
  switch (v) {
    case 'sandbox':
    case 'test':
    case 'staging':
      return 'sandbox';
    case 'live':
    case 'production':
    case 'prod':
      return 'live';
  }
  throw errConfig(`\`${v}\` is not a mode (sandbox or live)`);
}

export type Storage = 'central' | 'scoped';

/** Parse a storage word: central, or scoped|tenant. */
export function parseStorage(value: string): Storage | undefined {
  switch (value.trim().toLowerCase()) {
    case 'central':
      return 'central';
    case 'scoped':
    case 'tenant':
      return 'scoped';
  }
  return undefined;
}

export type AmountPolicy = 'exact' | 'at_least';

/** Parse an amount policy: exact, or at_least|at-least|covers. */
export function parseAmountPolicy(value: string): AmountPolicy | undefined {
  switch (value.trim().toLowerCase()) {
    case 'exact':
      return 'exact';
    case 'at_least':
    case 'at-least':
    case 'covers':
      return 'at_least';
  }
  return undefined;
}

/** Options every gateway reads besides its own. */
export const commonOptions = ['enabled', 'methods', 'currencies', 'min_minor', 'max_minor', 'amount_policy', 'label', 'logo'];

export const REDACTED = '[redacted]';

/** A credential value: never printed, logged or serialized. */
export class Secret {
  readonly #value: string;

  constructor(value: string) {
    this.#value = value;
  }

  expose(): string {
    return this.#value;
  }

  isEmpty(): boolean {
    return this.#value.trim() === '';
  }

  toString(): string {
    return REDACTED;
  }

  toJSON(): string {
    return REDACTED;
  }

  [Symbol.for('nodejs.util.inspect.custom')](): string {
    return REDACTED;
  }
}

/** The keys a driver reads (EGYPAY_<GATEWAY>_<KEY>). */
export interface ConfigKeys {
  secrets: string[];
  options: string[];
  required: string[];
}

/** The required keys a config lacks. */
export function missingKeys(keys: ConfigKeys, config: DriverConfig): string[] {
  const out: string[] = [];
  for (const key of keys.required) {
    if (keys.secrets.includes(key)) {
      if (config.secretOrUndefined(key) === undefined) out.push(key);
    } else if (config.get(key) === undefined) {
      out.push(key);
    }
  }
  return out;
}

/** A gateway's resolved configuration: the driver, mode, credentials and options. */
export class DriverConfig {
  name: string;
  driver: string;
  mode: Mode;
  credentials: Map<string, Secret>;
  options: Map<string, string>;

  constructor(driver: string, name = driver) {
    this.name = name;
    this.driver = driver;
    this.mode = 'sandbox';
    this.credentials = new Map();
    this.options = new Map();
  }

  clone(): DriverConfig {
    const out = new DriverConfig(this.driver, this.name);
    out.mode = this.mode;
    out.credentials = new Map(this.credentials);
    out.options = new Map(this.options);
    return out;
  }

  using(driver: string): this {
    this.driver = driver;
    return this;
  }

  named(name: string): this {
    this.name = name;
    return this;
  }

  withMode(mode: Mode): this {
    this.mode = mode;
    return this;
  }

  credential(key: string, value: string): this {
    this.credentials.set(key, new Secret(value));
    return this;
  }

  option(key: string, value: string): this {
    this.options.set(key, value);
    return this;
  }

  /** A credential, or not_configured when missing or blank. */
  secret(key: string): string {
    const v = this.secretOrUndefined(key);
    if (v === undefined) throw errNotConfigured(this.name, key);
    return v;
  }

  secretOrUndefined(key: string): string | undefined {
    const s = this.credentials.get(key);
    return s && !s.isEmpty() ? s.expose() : undefined;
  }

  /** An option, or not_configured. */
  require(key: string): string {
    const v = this.get(key);
    if (v === undefined) throw errNotConfigured(this.name, key);
    return v;
  }

  /** An option, trimmed; undefined when missing or blank. */
  get(key: string): string | undefined {
    const v = this.options.get(key);
    if (v === undefined) return undefined;
    const t = v.trim();
    return t === '' ? undefined : t;
  }

  getOr(key: string, fallback: string): string {
    return this.get(key) ?? fallback;
  }

  /** The base URL: the `base_url` option, else the mode's, without a trailing slash. */
  baseUrl(sandbox: string, live: string): string {
    const base = this.get('base_url') ?? (this.mode === 'live' ? live : sandbox);
    return base.replace(/\/+$/, '');
  }

  isEnabled(): boolean {
    const v = this.get('enabled');
    if (v === undefined) return true;
    return !['false', '0', 'no', 'off'].includes(v.toLowerCase());
  }

  methods(): string[] | undefined {
    return csv(this.get('methods'));
  }

  currencies(): string[] | undefined {
    return csv(this.get('currencies'))?.map((c) => c.toUpperCase());
  }

  private intOption(key: string): bigint | undefined {
    const v = this.get(key);
    if (v === undefined || !/^[+-]?\d+$/.test(v)) return undefined;
    const n = BigInt(v);
    if (n > 2n ** 63n - 1n || n < -(2n ** 63n)) return undefined;
    return n;
  }

  minMinor(): bigint | undefined {
    return this.intOption('min_minor');
  }

  maxMinor(): bigint | undefined {
    return this.intOption('max_minor');
  }

  amountPolicy(): AmountPolicy {
    const v = this.get('amount_policy');
    return (v !== undefined ? parseAmountPolicy(v) : undefined) ?? 'exact';
  }

  label(): string {
    return this.getOr('label', this.name);
  }

  logo(): string {
    return this.getOr('logo', this.driver);
  }

  /** Every non-empty credential value (to redact). */
  secretValues(): string[] {
    const out: string[] = [];
    for (const s of this.credentials.values()) if (s.expose() !== '') out.push(s.expose());
    return out;
  }

  /** Read EGYPAY_<NAME>_<KEY> variables for these keys, the mode and the driver. */
  readEnv(env: (key: string) => string | undefined, secrets: string[], options: string[]): this {
    const prefix = 'EGYPAY_' + envName(this.name) + '_';
    for (const key of secrets) {
      const v = env(prefix + key.toUpperCase());
      if (v !== undefined) this.credential(key, v);
    }
    for (const key of options) {
      const v = env(prefix + key.toUpperCase());
      if (v !== undefined) this.option(key, v);
    }
    const mode = env(prefix + 'MODE');
    if (mode !== undefined) {
      try {
        this.mode = parseMode(mode);
      } catch {
        // an unknown mode keeps the current one
      }
    }
    const driver = env(prefix + 'DRIVER');
    if (driver !== undefined) this.driver = driver;
    return this;
  }

  /** A JSON form with every secret redacted. */
  toJSON(): Record<string, unknown> {
    const credentials: Record<string, string> = {};
    for (const k of this.credentials.keys()) credentials[k] = REDACTED;
    return {
      name: this.name,
      driver: this.driver,
      mode: this.mode,
      credentials,
      options: Object.fromEntries(this.options),
    };
  }
}

function csv(value: string | undefined): string[] | undefined {
  if (value === undefined) return undefined;
  const out: string[] = [];
  for (const part of value.split(',')) {
    const p = part.trim().toLowerCase();
    if (p !== '') out.push(p);
  }
  return out;
}

/** A gateway name's environment segment: upper-case letters and digits, anything else `_`. */
export function envName(name: string): string {
  let out = '';
  for (const ch of name) {
    if (ch >= 'a' && ch <= 'z') out += ch.toUpperCase();
    else if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) out += ch;
    else out += '_';
  }
  return out;
}

/** A comma-separated list, trimmed, blanks dropped. */
export function list(value: string): string[] {
  return value
    .split(',')
    .map((p) => p.trim())
    .filter((p) => p !== '');
}
