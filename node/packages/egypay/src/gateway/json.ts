/**
 * Lossless JSON. Provider payloads are decoded with every number kept as its source text
 * ({@link JsonNumber}), because signed strings are built from those texts (`100` and `100.0` sign
 * differently), and amounts can exceed 2^53. Objects are encoded with their keys sorted, like a
 * map in the other implementations, unless {@link EncodeOptions.sortKeys} is false.
 */

/** A JSON number kept as its source text. */
export class JsonNumber {
  constructor(readonly text: string) {}

  toString(): string {
    return this.text;
  }

  /** The number as a JavaScript number (may lose precision). */
  toNumber(): number {
    return Number(this.text);
  }

  /** The number as a bigint, or undefined when it is not an integer. */
  toBigInt(): bigint | undefined {
    if (!/^-?\d+$/.test(this.text)) return undefined;
    return BigInt(this.text);
  }
}

/** A decoded JSON value. */
export type Json = null | boolean | string | JsonNumber | Json[] | { [key: string]: Json };

/** A decoded JSON object. */
export type JsonObject = { [key: string]: Json };

type Reviver = (this: unknown, key: string, value: unknown, context?: { source?: string }) => unknown;

const reviver: Reviver = (_key, value, context) => {
  if (typeof value === 'number') {
    return new JsonNumber(context?.source ?? String(value));
  }
  return value;
};

const utf8 = new TextDecoder('utf-8');

/** Decode JSON from bytes or text, keeping numbers as {@link JsonNumber}. Throws on bad JSON. */
export function decodeJson(data: Uint8Array | string): Json {
  const text = typeof data === 'string' ? data : utf8.decode(data);
  return JSON.parse(text, reviver as (this: unknown, key: string, value: unknown) => unknown) as Json;
}

/** Decode JSON or return undefined when it isn't. */
export function tryDecodeJson(data: Uint8Array | string): Json | undefined {
  try {
    return decodeJson(data);
  } catch {
    return undefined;
  }
}

export interface EncodeOptions {
  /** Sort object keys (map semantics). Default true. */
  sortKeys?: boolean;
}

function encodeString(value: string): string {
  return JSON.stringify(value).replace(/\u2028/g, '\\u2028').replace(/\u2029/g, '\\u2029');
}

function formatNumber(value: number): string {
  if (!Number.isFinite(value)) throw new TypeError(`JSON cannot encode ${value}`);
  return JSON.stringify(value);
}

function encodeInto(value: unknown, sortKeys: boolean, out: string[]): void {
  if (value === null || value === undefined) {
    out.push('null');
    return;
  }
  switch (typeof value) {
    case 'string':
      out.push(encodeString(value));
      return;
    case 'boolean':
      out.push(value ? 'true' : 'false');
      return;
    case 'number':
      out.push(formatNumber(value));
      return;
    case 'bigint':
      out.push(value.toString());
      return;
    case 'function':
    case 'symbol':
      out.push('null');
      return;
  }
  if (value instanceof JsonNumber) {
    out.push(value.text);
    return;
  }
  if (value instanceof Uint8Array) {
    out.push(encodeString(Buffer.from(value).toString('base64')));
    return;
  }
  if (value instanceof Date) {
    out.push(encodeString(value.toISOString()));
    return;
  }
  const withToJson = value as { toJSON?: () => unknown };
  if (typeof withToJson.toJSON === 'function') {
    encodeInto(withToJson.toJSON(), sortKeys, out);
    return;
  }
  if (Array.isArray(value)) {
    out.push('[');
    value.forEach((item, index) => {
      if (index > 0) out.push(',');
      encodeInto(item, sortKeys, out);
    });
    out.push(']');
    return;
  }
  if (value instanceof Map) {
    const object: Record<string, unknown> = {};
    for (const [k, v] of value) object[String(k)] = v;
    encodeInto(object, true, out);
    return;
  }
  const record = value as Record<string, unknown>;
  let keys = Object.keys(record).filter((k) => record[k] !== undefined);
  if (sortKeys) keys = keys.sort(compareKeys);
  out.push('{');
  keys.forEach((key, index) => {
    if (index > 0) out.push(',');
    out.push(encodeString(key), ':');
    encodeInto(record[key], sortKeys, out);
  });
  out.push('}');
}

/** Compare keys by their UTF-8 bytes (the order the other implementations sort map keys in). */
export function compareKeys(a: string, b: string): number {
  if (a === b) return 0;
  const left = Buffer.from(a, 'utf8');
  const right = Buffer.from(b, 'utf8');
  return Buffer.compare(left, right);
}

/** Encode a value as compact JSON (keys sorted unless `sortKeys: false`). */
export function encodeJson(value: unknown, options: EncodeOptions = {}): string {
  const out: string[] = [];
  encodeInto(value, options.sortKeys ?? true, out);
  return out.join('');
}

/** Encode a value as JSON bytes. */
export function encodeJsonBytes(value: unknown, options: EncodeOptions = {}): Buffer {
  return Buffer.from(encodeJson(value, options), 'utf8');
}

/** The JSON value of anything encodable (encode, then decode). */
export function toValue(value: unknown): Json {
  return decodeJson(encodeJson(value));
}

/** Whether a value is a JSON object (not an array, not null). */
export function isObject(value: unknown): value is JsonObject {
  return (
    typeof value === 'object' &&
    value !== null &&
    !Array.isArray(value) &&
    !(value instanceof JsonNumber) &&
    !(value instanceof Uint8Array)
  );
}

/** Resolve a JSON pointer (RFC 6901). */
export function pointer(value: unknown, path: string): { found: boolean; value: unknown } {
  if (path === '') return { found: true, value };
  if (!path.startsWith('/')) return { found: false, value: undefined };
  let current: unknown = value;
  for (const raw of path.slice(1).split('/')) {
    const token = raw.replaceAll('~1', '/').replaceAll('~0', '~');
    if (Array.isArray(current)) {
      if (!/^\d+$/.test(token) || (token.length > 1 && token[0] === '0')) {
        return { found: false, value: undefined };
      }
      const index = Number(token);
      if (index >= current.length) return { found: false, value: undefined };
      current = current[index];
    } else if (isObject(current)) {
      if (!Object.prototype.hasOwnProperty.call(current, token)) return { found: false, value: undefined };
      current = current[token];
    } else {
      return { found: false, value: undefined };
    }
  }
  return { found: true, value: current };
}

/**
 * A scalar at a pointer as text: strings (non-empty), numbers (their text, see
 * {@link numberText}) and booleans. Undefined when missing, null, an object or an empty string.
 */
export function text(value: unknown, path: string): string | undefined {
  const found = pointer(value, path);
  if (!found.found) return undefined;
  const v = found.value;
  if (typeof v === 'string') return v === '' ? undefined : v;
  if (v instanceof JsonNumber) return numberText(v);
  if (typeof v === 'number') return numberText(new JsonNumber(JSON.stringify(v)));
  if (typeof v === 'bigint') return v.toString();
  if (typeof v === 'boolean') return v ? 'true' : 'false';
  return undefined;
}

/** The first pointer that has text. */
export function firstText(value: unknown, ...paths: string[]): string | undefined {
  for (const path of paths) {
    const t = text(value, path);
    if (t !== undefined) return t;
  }
  return undefined;
}

/** Any value as text: strings as is, null as "", numbers as their text, the rest as JSON. */
export function valueText(value: unknown): string {
  if (typeof value === 'string') return value;
  if (value === null || value === undefined) return '';
  if (value instanceof JsonNumber) return numberText(value);
  return encodeJson(value);
}

/**
 * A number's text the way the reference implementation prints it: integers as is, other numbers
 * as the shortest float text with at least one decimal (`1.0`, `100.5`), in exponent form below
 * 1e-5 or from 1e16 (`1e16`, `1.5e-7`).
 */
export function numberText(n: JsonNumber): string {
  const t = n.text;
  if (/^-?\d+$/.test(t)) {
    // Within i64 or u64, integers print as is.
    const big = BigInt(t);
    if (big >= -(2n ** 63n) && big < 2n ** 64n) return t;
  }
  const f = Number(t);
  if (!Number.isFinite(f)) return t;
  const abs = Math.abs(f);
  if (abs !== 0 && (abs < 1e-5 || abs >= 1e16)) {
    // Shortest round-trip mantissa with an exponent: 1e16, 1.5e-7.
    let out = f.toExponential();
    out = out.replace('e+', 'e');
    return out;
  }
  let out = shortestFixed(f);
  if (!out.includes('.')) out += '.0';
  return out;
}

function shortestFixed(f: number): string {
  // JavaScript's shortest round-trip representation, expanded to fixed notation.
  const s = String(f);
  if (!/e/i.test(s)) return s;
  const [mantissa, expText] = s.split(/e/i);
  const exp = Number(expText);
  const negative = mantissa.startsWith('-');
  const digits = mantissa.replace('-', '').replace('.', '');
  const pointAt = (mantissa.replace('-', '').indexOf('.') === -1 ? mantissa.replace('-', '').length : mantissa.replace('-', '').indexOf('.')) + exp;
  let out: string;
  if (pointAt <= 0) out = '0.' + '0'.repeat(-pointAt) + digits;
  else if (pointAt >= digits.length) out = digits + '0'.repeat(pointAt - digits.length);
  else out = digits.slice(0, pointAt) + '.' + digits.slice(pointAt);
  return (negative ? '-' : '') + out;
}

/** Parse a decimal integer text (JSON number, string or bigint) as bigint. */
export function toBigIntValue(value: unknown): bigint | undefined {
  if (typeof value === 'bigint') return value;
  if (value instanceof JsonNumber) return value.toBigInt();
  if (typeof value === 'number' && Number.isInteger(value)) return BigInt(value);
  if (typeof value === 'string' && /^-?\d+$/.test(value.trim())) return BigInt(value.trim());
  return undefined;
}
