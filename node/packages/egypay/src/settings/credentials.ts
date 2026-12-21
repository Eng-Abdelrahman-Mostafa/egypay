import { DriverConfig, commonOptions, type Mode } from '../gateway/config.js';
import type { Ctx } from '../gateway/ctx.js';
import { asError, errConfig, errNotConfigured } from '../gateway/errors.js';
import { encodeJson } from '../gateway/json.js';
import { CENTRAL_OWNER, type Owner } from '../gateway/scope.js';
import { cryptFromEnv, type Crypt } from './crypt.js';
import { jsonText, numberClassText, numberOf, trimSpace } from './json.js';
import { unserialize } from './php.js';

/** One stored setting: its JSON value and, for a central value, whether tenants can't override it. */
export interface Value {
  value: unknown;
  locked: boolean;
}

/** A settings group's stored properties, by property name. */
export type Values = Map<string, Value>;

/** A source of per-owner setting values (normally the settings table). */
export interface Provider {
  /**
   * The values of group stored for owner; properties it has nothing for are left out. A failed
   * read is an error: a value that can't be read is never replaced by a default.
   */
  load(ctx: Ctx, owner: Owner, group: string): Promise<Values> | Values;
}

const rowKey = (owner: Owner, group: string) => JSON.stringify([owner, group]);

/** Setting values held in memory (tests, or values built in code). */
export class MemoryProvider implements Provider {
  readonly #rows = new Map<string, Values>();

  /** Store property name of group for owner. */
  set(owner: Owner, group: string, name: string, value: Value): this {
    const key = rowKey(owner, group);
    let values = this.#rows.get(key);
    if (values === undefined) {
      values = new Map();
      this.#rows.set(key, values);
    }
    values.set(name, value);
    return this;
  }

  /** A copy of the values stored for owner and group. */
  load(_ctx: Ctx, owner: Owner, group: string): Values {
    return new Map(this.#rows.get(rowKey(owner, group)) ?? []);
  }
}

/** An empty in-memory provider. */
export function newMemoryProvider(): MemoryProvider {
  return new MemoryProvider();
}

type Kind = 'option' | 'secret' | 'encrypted' | 'maybe_encrypted';

interface Field {
  property: string;
  key: string;
  kind: Kind;
}

/**
 * How one settings group maps to a driver's config: which property fills which credential or
 * option, which are encrypted, and which properties hold the mode and whether the gateway is
 * enabled. No group or property name is hard-coded.
 */
export class CredentialMap {
  readonly #group: string;
  /** @internal */
  readonly fields: Field[] = [];
  /** @internal */
  modeProperty = '';
  /** @internal */
  enabledProperty = '';
  /** @internal */
  driverName = '';

  constructor(group: string) {
    this.#group = group;
  }

  #push(key: string, property: string, kind: Kind): this {
    this.fields.push({ property, key, kind });
    return this;
  }

  /** Read driver option key from property (plain text). */
  field(key: string, property: string): this {
    return this.#push(key, property, 'option');
  }

  /** Read driver secret key from property, stored in plain text. */
  secret(key: string, property: string): this {
    return this.#push(key, property, 'secret');
  }

  /**
   * Read driver secret key from property, stored encrypted with Crypt::encrypt or
   * Crypt::encryptString. A value that doesn't decrypt is an error, never used as is.
   */
  encrypted(key: string, property: string): this {
    return this.#push(key, property, 'encrypted');
  }

  /**
   * Read driver secret key from property, decrypted when it is a Crypt envelope and used as is
   * otherwise (while an application migrates its values to encryption).
   */
  maybeEncrypted(key: string, property: string): this {
    return this.#push(key, property, 'maybe_encrypted');
  }

  /**
   * Read the mode from property: live/production/prod is live, test/sandbox/staging/testing is
   * sandbox; anything else is an error (never live by accident).
   */
  modeField(property: string): this {
    this.modeProperty = property;
    return this;
  }

  /**
   * Read whether the gateway is enabled from property (a falsy value disables new checkouts;
   * webhooks of earlier payments are still verified).
   */
  enabledField(property: string): this {
    this.enabledProperty = property;
    return this;
  }

  /** Set the driver behind this config, when the config name isn't the driver's. */
  driver(driver: string): this {
    this.driverName = driver;
    return this;
  }

  /** The settings group. */
  group(): string {
    return this.#group;
  }
}

/** A map reading settings group group. */
export function newCredentialMap(group: string): CredentialMap {
  return new CredentialMap(group);
}

/**
 * Supplies the configured (environment) config of a gateway name: its driver, mode and the
 * common options that stay for a settings-backed owner.
 */
export interface Base {
  driver(name: string): DriverConfig;
}

/**
 * A Base from a fixed set of configs, by name; a name without one is a bare sandbox config using
 * the driver of the same name.
 */
export class BaseConfigs implements Base {
  readonly #configs: Map<string, DriverConfig>;

  constructor(configs: Map<string, DriverConfig> | Record<string, DriverConfig> = new Map()) {
    this.#configs = configs instanceof Map ? new Map(configs) : new Map(Object.entries(configs));
  }

  /** The name's config (a copy). */
  driver(name: string): DriverConfig {
    const c = this.#configs.get(name);
    return c ? c.clone() : new DriverConfig(name);
  }
}

/** Whether value looks like a Laravel Crypt envelope: base64 of a JSON object with iv, value and mac. */
export function looksEncrypted(value: string): boolean {
  const text = trimSpace(value);
  if (/[\r\n]/.test(text)) return false;
  if (!/^[A-Za-z0-9+/]*={0,2}$/.test(text) || text.length % 4 !== 0) return false;
  const data = Buffer.from(text, 'base64');
  if (data.toString('base64') !== text) return false;
  let envelope: unknown;
  try {
    envelope = JSON.parse(data.toString('utf8'));
  } catch {
    return false;
  }
  if (typeof envelope !== 'object' || envelope === null || Array.isArray(envelope)) return false;
  const has = (k: string) => Object.prototype.hasOwnProperty.call(envelope, k);
  return has('iv') && has('value') && has('mac');
}

/**
 * Reads driver configs from settings groups, central and per tenant.
 *
 * Every owner is read on its own: a tenant gets only the rows stored for it, never the central
 * account's secrets, unless {@link inheritCentral} says so (a platform whose tenants all sell
 * through its account).
 */
export class Credentials {
  readonly #provider: Provider;
  readonly #maps = new Map<string, CredentialMap>();
  #crypt: Crypt | undefined;
  #inheritCentral = false;
  #unmappedFromConfig = true;

  constructor(provider: Provider) {
    this.#provider = provider;
  }

  /** Read driver config name with m. */
  map(name: string, m: CredentialMap): this {
    this.#maps.set(name, m);
    return this;
  }

  /** Decrypt with crypt instead of the application key (APP_KEY; values written by another application). */
  withCrypt(crypt: Crypt): this {
    this.#crypt = crypt;
    return this;
  }

  /** Use the central rows for a tenant that has none for a driver. Off by default. */
  inheritCentral(inherit: boolean): this {
    this.#inheritCentral = inherit;
    return this;
  }

  /** Whether drivers without a map fall back to the base config (default true); otherwise not configured. */
  unmappedFromConfig(fallback: boolean): this {
    this.#unmappedFromConfig = fallback;
    return this;
  }

  #decrypt(group: string, property: string, payload: string): string {
    const crypt = this.#crypt ?? cryptFromEnv();
    let plain: string;
    try {
      plain = crypt.decryptString(payload);
    } catch (error) {
      throw errConfig(`settings \`${group}.${property}\`: ${asError(error).detail}`);
    }
    // Crypt::encrypt serializes the value first; Crypt::encryptString doesn't.
    let value: unknown;
    try {
      value = unserialize(plain);
    } catch {
      return plain;
    }
    const text = settingText(value);
    if (text === undefined) throw errConfig(`settings \`${group}.${property}\` decrypted to null`);
    return text;
  }

  async #rows(ctx: Ctx, owner: Owner, m: CredentialMap): Promise<Values> {
    const rows = await this.#provider.load(ctx, owner, m.group());
    if (rows.size === 0 && this.#inheritCentral && owner !== CENTRAL_OWNER) {
      return this.#provider.load(ctx, CENTRAL_OWNER, m.group());
    }
    return rows;
  }

  /**
   * The config for gateway name of owner, read from its settings group. base supplies the
   * configured driver, mode and common options (none: a bare sandbox config named after the
   * driver). A name without a map is base's config (or not_configured when unmappedFromConfig
   * is off).
   *
   * Provider errors, a value that doesn't decrypt and an unknown mode are errors.
   */
  async read(ctx: Ctx, owner: Owner, name: string, base: Base = new BaseConfigs()): Promise<DriverConfig> {
    const m = this.#maps.get(name);
    if (m === undefined) {
      if (this.#unmappedFromConfig) return base.driver(name);
      throw errNotConfigured(name, 'a settings map');
    }
    const rows = await this.#rows(ctx, owner, m);
    const defaults = base.driver(name);
    const driver = m.driverName !== '' ? m.driverName : defaults.driver;
    const config = new DriverConfig(driver).named(name).withMode(defaults.mode);
    // Availability and display options from the base config stay; credentials don't leak from
    // the environment into a settings-backed owner.
    for (const [key, value] of defaults.options) {
      if (commonOptions.includes(key)) config.options.set(key, value);
    }
    for (const f of m.fields) {
      const row = rows.get(f.property);
      if (row === undefined) continue;
      let value = settingText(row.value);
      if (value === undefined || value === '') continue;
      if (f.kind === 'encrypted' || (f.kind === 'maybe_encrypted' && looksEncrypted(value))) {
        value = this.#decrypt(m.group(), f.property, value);
      }
      if (f.kind === 'option') config.option(f.key, value);
      else config.credential(f.key, value);
    }
    if (m.modeProperty !== '') {
      const row = rows.get(m.modeProperty);
      if (row !== undefined) {
        const mode = settingText(row.value);
        if (mode !== undefined) config.mode = parseSettingsMode(mode, m.group());
      }
    }
    if (m.enabledProperty !== '') {
      const row = rows.get(m.enabledProperty);
      if (row !== undefined) config.option('enabled', truthy(row.value) ? 'true' : 'false');
    }
    return config;
  }
}

/** Credentials read through provider. */
export function newCredentials(provider: Provider): Credentials {
  return new Credentials(provider);
}

/**
 * A stored value as text: undefined for null; strings as they are, numbers and booleans as JSON
 * writes them, arrays and objects as compact JSON.
 */
export function settingText(value: unknown): string | undefined {
  if (value === null || value === undefined) return undefined;
  if (typeof value === 'string') return value;
  if (typeof value === 'boolean') return value ? 'true' : 'false';
  const n = numberOf(value);
  if (n !== undefined && !n.invalid) return numberClassText(n);
  try {
    return jsonText(value);
  } catch {
    return encodeJson(value);
  }
}

function parseSettingsMode(value: string, group: string): Mode {
  const v = asciiLower(trimSpace(value));
  switch (v) {
    case 'live':
    case 'production':
    case 'prod':
      return 'live';
    case 'test':
    case 'sandbox':
    case 'staging':
    case 'testing':
      return 'sandbox';
  }
  throw errConfig(`settings group \`${group}\`: unknown mode \`${v}\``);
}

function truthy(value: unknown): boolean {
  if (typeof value === 'boolean') return value;
  if (typeof value === 'string') {
    switch (asciiLower(trimSpace(value))) {
      case '':
      case '0':
      case 'false':
      case 'no':
      case 'off':
        return false;
    }
    return true;
  }
  const n = numberOf(value);
  if (n !== undefined) return n.isInt && n.int !== 0n;
  return false;
}

/** Lowercase ASCII letters only. */
function asciiLower(s: string): string {
  return s.replace(/[A-Z]/g, (c) => c.toLowerCase());
}
