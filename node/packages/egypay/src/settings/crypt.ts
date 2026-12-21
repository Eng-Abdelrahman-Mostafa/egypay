import { isUtf8 } from 'node:buffer';
import { createCipheriv, createDecipheriv, createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { errConfig } from '../gateway/errors.js';
import { trimSpace } from './json.js';
import { serialize, unserialize } from './php.js';

/** The ciphers Laravel's encrypter supports. */
export const Cipher = {
  AES128CBC: 'aes-128-cbc',
  /** Laravel's default cipher. */
  AES256CBC: 'aes-256-cbc',
  AES128GCM: 'aes-128-gcm',
  AES256GCM: 'aes-256-gcm',
} as const;
export type Cipher = (typeof Cipher)[keyof typeof Cipher];

const ciphers: readonly string[] = Object.values(Cipher);

/** Parse a cipher name (any case), as APP_CIPHER holds it. */
export function parseCipher(name: string): Cipher {
  const c = name.toLowerCase();
  if (ciphers.includes(c)) return c as Cipher;
  throw errConfig(
    `the cipher \`${name}\` isn't supported; supported ciphers are: aes-128-cbc, aes-256-cbc, aes-128-gcm, aes-256-gcm`,
  );
}

/** The cipher's key length in bytes. */
export function cipherKeySize(c: Cipher): number {
  return c === Cipher.AES128CBC || c === Cipher.AES128GCM ? 16 : 32;
}

const isAead = (c: Cipher) => c === Cipher.AES128GCM || c === Cipher.AES256GCM;
const ivSize = (c: Cipher) => (isAead(c) ? 12 : 16);

/** Strict standard padded base64, refusing line breaks and non-canonical padding bits. */
function strictBase64(text: string): Buffer | undefined {
  if (/[\r\n]/.test(text)) return undefined;
  if (!/^[A-Za-z0-9+/]*={0,2}$/.test(text) || text.length % 4 !== 0) return undefined;
  const out = Buffer.from(text, 'base64');
  return out.toString('base64') === text ? out : undefined;
}

function parseKey(c: Cipher, key: string): Buffer {
  let raw: Buffer = Buffer.from(key, 'utf8');
  if (key.startsWith('base64:')) {
    const decoded = strictBase64(key.slice(7));
    if (decoded === undefined) throw new Error("the application encryption key isn't valid base64");
    raw = decoded;
  }
  if (raw.length !== cipherKeySize(c)) {
    throw new Error(
      `the application encryption key is ${raw.length} bytes, but ${c.toUpperCase()} needs ${cipherKeySize(c)}`,
    );
  }
  return raw;
}

// Laravel's own decrypt messages, kept word for word.
const INVALID_PAYLOAD = 'The payload is invalid.';
const INVALID_MAC = 'The MAC is invalid.';
const FAILED = 'Could not decrypt the data.';

interface Envelope {
  iv: string;
  value: string;
  mac: string;
  tag: string;
}

/** Read base64(json({"iv", "value", "mac", "tag"})): iv, value and mac required strings, tag optional. */
function decodeEnvelope(payload: string): Envelope | undefined {
  const data = strictBase64(trimSpace(payload));
  if (data === undefined) return undefined;
  let fields: unknown;
  try {
    fields = JSON.parse(data.toString('utf8'));
  } catch {
    return undefined;
  }
  if (typeof fields !== 'object' || fields === null || Array.isArray(fields)) return undefined;
  const record = fields as Record<string, unknown>;
  const has = (name: string) => Object.prototype.hasOwnProperty.call(record, name);
  const str = (name: string, required: boolean): string | undefined => {
    if (!has(name)) return required ? undefined : '';
    const v = record[name];
    return typeof v === 'string' ? v : undefined;
  };
  const iv = str('iv', true);
  const value = str('value', true);
  const mac = str('mac', true);
  const tag = str('tag', false);
  if (iv === undefined || value === undefined || mac === undefined || tag === undefined) return undefined;
  return { iv, value, mac, tag };
}

function sign(key: Buffer, ...parts: string[]): Buffer {
  const h = createHmac('sha256', key);
  for (const p of parts) h.update(p, 'utf8');
  return h.digest();
}

/** Decrypt and remove PKCS#7 padding; undefined for a bad length or padding. */
function cbcDecrypt(c: Cipher, key: Buffer, iv: Buffer, ciphertext: Buffer): Buffer | undefined {
  if (ciphertext.length === 0 || ciphertext.length % 16 !== 0) return undefined;
  const decipher = createDecipheriv(c, key, iv);
  decipher.setAutoPadding(false);
  const out = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  const pad = out[out.length - 1];
  if (pad === 0 || pad > 16) return undefined;
  for (let i = out.length - pad; i < out.length; i++) if (out[i] !== pad) return undefined;
  return out.subarray(0, out.length - pad);
}

const inspect = Symbol.for('nodejs.util.inspect.custom');

/**
 * Decrypts (and encrypts) values the way Laravel's Crypt facade does.
 *
 * Crypt::encrypt($value) serializes the value with PHP's serialize() and encrypts it with the
 * application key: AES-256-CBC (or the configured cipher) with a random IV, a SHA-256 HMAC over
 * base64(iv) . base64(ciphertext), and the envelope base64(json({"iv", "value", "mac", "tag"})).
 * Crypt::encryptString($value) skips the serialization. spatie/laravel-settings stores encrypted
 * properties with Crypt::encrypt.
 *
 * Decryption tries the current key first and then each previous key (key rotation); encryption
 * always uses the current key.
 */
export class Crypt {
  readonly #keys: Buffer[];
  readonly #cipher: Cipher;

  private constructor(keys: Buffer[], cipher: Cipher) {
    this.#keys = keys;
    this.#cipher = cipher;
  }

  /** @internal Use {@link newCrypt} / {@link newCryptWithCipher}. */
  static create(key: string, cipher: Cipher, previous: string[]): Crypt {
    const c = parseCipher(cipher);
    let current: Buffer;
    try {
      current = parseKey(c, key);
    } catch (error) {
      throw errConfig(`invalid encryption key: ${(error as Error).message}`);
    }
    const keys = [current];
    previous.forEach((p, i) => {
      try {
        keys.push(parseKey(c, p));
      } catch {
        throw errConfig(
          `invalid encryption key: key ${i + 1} of \`APP_PREVIOUS_KEYS\` isn't a valid ${c.toUpperCase()} key`,
        );
      }
    });
    return new Crypt(keys, c);
  }

  /** The cipher in use. */
  cipher(): Cipher {
    return this.#cipher;
  }

  /** Names the cipher, never the keys. */
  toString(): string {
    return `Crypt(${this.#cipher.toUpperCase()})`;
  }

  toJSON(): string {
    return this.toString();
  }

  [inspect](): string {
    return this.toString();
  }

  /**
   * Decrypt a Crypt::encrypt payload and unserialize the PHP value inside (see
   * {@link unserialize} for the values it returns).
   *
   * An invalid payload, one tampered with (bad MAC) or encrypted with another key, or one holding
   * a PHP value other than a scalar or an array of scalars and arrays, is a config error.
   */
  decrypt(payload: string): unknown {
    return unserialize(this.decryptString(payload));
  }

  /** Decrypt a Crypt::encryptString payload. Errors as {@link decrypt}. */
  decryptString(payload: string): string {
    try {
      return this.#decrypt(payload);
    } catch (error) {
      throw errConfig(`cannot decrypt a value: ${(error as Error).message}`);
    }
  }

  /** Encrypt like Crypt::encrypt($value): see {@link serialize} for the values it takes. */
  encrypt(value: unknown): string {
    return this.encryptString(serialize(value));
  }

  /** Encrypt like Crypt::encryptString($value). */
  encryptString(value: string): string {
    const c = this.#cipher;
    const iv = randomBytes(ivSize(c));
    const key = this.#keys[0];
    let ciphertext: Buffer;
    let tag = Buffer.alloc(0);
    if (isAead(c)) {
      const cipher = createCipheriv(c, key, iv);
      ciphertext = Buffer.concat([cipher.update(value, 'utf8'), cipher.final()]);
      tag = cipher.getAuthTag();
    } else {
      const cipher = createCipheriv(c, key, iv);
      ciphertext = Buffer.concat([cipher.update(value, 'utf8'), cipher.final()]);
    }
    const ivText = iv.toString('base64');
    const valueText = ciphertext.toString('base64');
    const mac = isAead(c) ? '' : sign(key, ivText, valueText).toString('hex');
    const envelope = JSON.stringify({ iv: ivText, value: valueText, mac, tag: tag.toString('base64') });
    return Buffer.from(envelope, 'utf8').toString('base64');
  }

  #decrypt(payload: string): string {
    const c = this.#cipher;
    const e = decodeEnvelope(payload);
    if (e === undefined) throw new Error(INVALID_PAYLOAD);
    const iv = strictBase64(e.iv);
    const ciphertext = strictBase64(e.value);
    const tag = strictBase64(e.tag);
    if (iv === undefined || ciphertext === undefined || tag === undefined || iv.length !== ivSize(c)) {
      throw new Error(INVALID_PAYLOAD);
    }
    let plain: Buffer | undefined;
    if (isAead(c)) {
      if (tag.length !== 16) throw new Error(FAILED);
      for (const key of this.#keys) {
        try {
          const decipher = createDecipheriv(c, key, iv);
          decipher.setAuthTag(tag);
          plain = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
          break;
        } catch {
          // the next key
        }
      }
      if (plain === undefined) throw new Error(FAILED);
    } else {
      if (tag.length !== 0) throw new Error(FAILED);
      let key: Buffer | undefined;
      if (/^(?:[0-9a-fA-F]{2})*$/.test(e.mac)) {
        const mac = Buffer.from(e.mac, 'hex');
        for (const k of this.#keys) {
          const expected = sign(k, e.iv, e.value);
          if (expected.length === mac.length && timingSafeEqual(expected, mac)) {
            key = k;
            break;
          }
        }
      }
      if (key === undefined) throw new Error(INVALID_MAC);
      plain = cbcDecrypt(c, key, iv, ciphertext);
      if (plain === undefined) throw new Error(FAILED);
    }
    if (!isUtf8(plain)) throw new Error(FAILED);
    return plain.toString('utf8');
  }
}

/**
 * A Crypt with key (base64:… as in APP_KEY, or the raw key) and AES-256-CBC, Laravel's default
 * cipher. previous are older keys still accepted for decryption. A key of the wrong size or with
 * bad base64 is a config error.
 */
export function newCrypt(key: string, ...previous: string[]): Crypt {
  return Crypt.create(key, Cipher.AES256CBC, previous);
}

/** A Crypt with key, cipher and previous keys. */
export function newCryptWithCipher(key: string, cipher: Cipher, ...previous: string[]): Crypt {
  return Crypt.create(key, cipher, previous);
}

/**
 * The application's Crypt: APP_KEY, APP_PREVIOUS_KEYS (comma-separated) and APP_CIPHER (default
 * aes-256-cbc). No key is a config error.
 */
export function cryptFromEnv(env: (key: string) => string | undefined = (k) => process.env[k]): Crypt {
  const key = env('APP_KEY') ?? '';
  if (key === '') {
    throw errConfig("the application key can't be used: no application encryption key has been specified");
  }
  let c: Cipher = Cipher.AES256CBC;
  const name = trimSpace(env('APP_CIPHER') ?? '');
  if (name !== '') c = parseCipher(name);
  const previous: string[] = [];
  for (const p of (env('APP_PREVIOUS_KEYS') ?? '').split(',')) {
    const t = trimSpace(p);
    if (t !== '') previous.push(t);
  }
  return Crypt.create(key, c, previous);
}

/** A new random key for the cipher, as base64:…. */
export function generateKey(c: Cipher): string {
  return 'base64:' + randomBytes(cipherKeySize(c)).toString('base64');
}
