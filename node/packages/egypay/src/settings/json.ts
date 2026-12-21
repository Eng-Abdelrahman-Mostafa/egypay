import { JsonNumber, compareKeys } from '../gateway/json.js';

/**
 * An ordered string-keyed map: a PHP array that isn't a list, or a JSON object whose key order
 * matters (PHP arrays keep insertion order, and so does {@link serialize} for an OrderedMap).
 * Plain objects can't stand in: they enumerate integer-like keys first.
 */
export class OrderedMap {
  readonly #keys: string[] = [];
  readonly #values = new Map<string, unknown>();

  /** Set key to value; a new key goes last, an existing one keeps its position. */
  set(key: string, value: unknown): this {
    if (!this.#values.has(key)) this.#keys.push(key);
    this.#values.set(key, value);
    return this;
  }

  /** The key's value, or `found: false`. */
  get(key: string): { found: boolean; value: unknown } {
    return this.#values.has(key) ? { found: true, value: this.#values.get(key) } : { found: false, value: undefined };
  }

  /** The keys in order. */
  keys(): string[] {
    return [...this.#keys];
  }

  /** The number of entries. */
  get size(): number {
    return this.#keys.length;
  }

  /** The entries in order. */
  *entries(): IterableIterator<[string, unknown]> {
    for (const key of this.#keys) yield [key, this.#values.get(key)];
  }

  /** A plain object (for JSON encoding; key order may change for integer-like keys). */
  toJSON(): Record<string, unknown> {
    const out: Record<string, unknown> = {};
    for (const key of this.#keys) {
      Object.defineProperty(out, key, { value: this.#values.get(key), enumerable: true, writable: true, configurable: true });
    }
    return out;
  }
}

/** Go's strings.TrimSpace: trims Unicode white space. */
export function trimSpace(s: string): string {
  return s.replace(/^[\t\n\v\f\r \u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+/, '').replace(
    /[\t\n\v\f\r \u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+$/,
    '',
  );
}

const NUMBER = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/;
const WS = new Set([0x20, 0x09, 0x0a, 0x0d]);

class Parser {
  at = 0;
  constructor(readonly text: string) {}

  fail(what: string): never {
    throw new SyntaxError(`invalid JSON at ${this.at}: ${what}`);
  }

  skip(): void {
    while (this.at < this.text.length && WS.has(this.text.charCodeAt(this.at))) this.at++;
  }

  value(depth: number): unknown {
    if (depth > 10_000) this.fail('nested too deeply');
    this.skip();
    const c = this.text[this.at];
    switch (c) {
      case '{': {
        this.at++;
        const m = new OrderedMap();
        this.skip();
        if (this.text[this.at] === '}') {
          this.at++;
          return m;
        }
        for (;;) {
          this.skip();
          if (this.text[this.at] !== '"') this.fail('expected a key');
          const key = this.string();
          this.skip();
          if (this.text[this.at] !== ':') this.fail('expected `:`');
          this.at++;
          m.set(key, this.value(depth + 1));
          this.skip();
          const next = this.text[this.at++];
          if (next === '}') return m;
          if (next !== ',') this.fail('expected `,` or `}`');
        }
      }
      case '[': {
        this.at++;
        const list: unknown[] = [];
        this.skip();
        if (this.text[this.at] === ']') {
          this.at++;
          return list;
        }
        for (;;) {
          list.push(this.value(depth + 1));
          this.skip();
          const next = this.text[this.at++];
          if (next === ']') return list;
          if (next !== ',') this.fail('expected `,` or `]`');
        }
      }
      case '"':
        return this.string();
      case 't':
        return this.literal('true', true);
      case 'f':
        return this.literal('false', false);
      case 'n':
        return this.literal('null', null);
    }
    const m = NUMBER.exec(this.text.slice(this.at));
    if (!m) this.fail('unexpected character');
    this.at += m[0].length;
    return new JsonNumber(m[0]);
  }

  literal(word: string, value: unknown): unknown {
    if (!this.text.startsWith(word, this.at)) this.fail(`expected \`${word}\``);
    this.at += word.length;
    return value;
  }

  string(): string {
    const start = this.at;
    this.at++;
    for (;;) {
      if (this.at >= this.text.length) this.fail('unterminated string');
      const code = this.text.charCodeAt(this.at);
      if (code === 0x22) break;
      if (code < 0x20) this.fail('control character in a string');
      this.at += code === 0x5c ? 2 : 1;
    }
    this.at++;
    try {
      return JSON.parse(this.text.slice(start, this.at)) as string;
    } catch {
      return this.fail('invalid string');
    }
  }
}

/**
 * Decode JSON text keeping object key order: objects become {@link OrderedMap}, arrays arrays,
 * numbers {@link JsonNumber}, plus strings, booleans and null. Trailing data is an error.
 */
export function decodeOrderedJson(data: Uint8Array | string): unknown {
  const text = typeof data === 'string' ? data : Buffer.from(data).toString('utf8');
  const p = new Parser(text);
  const value = p.value(0);
  p.skip();
  if (p.at !== text.length) p.fail('trailing data after the JSON value');
  return value;
}

/**
 * A JSON number classified as a JSON parser that keeps integers exact sees it: a signed or
 * unsigned 64-bit integer, else a float.
 */
export interface NumberClass {
  isInt: boolean;
  isUint: boolean;
  /** The integer (signed or unsigned), when one. */
  int: bigint;
  /** The float value (also set for an unsigned integer). */
  float: number;
  invalid: boolean;
}

const I64_MIN = -(2n ** 63n);
const I64_MAX = 2n ** 63n - 1n;
const U64_MAX = 2n ** 64n - 1n;
const FLOAT = /^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/;

const floatClass = (f: number): NumberClass =>
  Number.isFinite(f)
    ? { isInt: false, isUint: false, int: 0n, float: f, invalid: false }
    : { isInt: false, isUint: false, int: 0n, float: 0, invalid: true };

const intClass = (i: bigint): NumberClass => ({ isInt: true, isUint: false, int: i, float: 0, invalid: false });

/** Classify a number's text. */
export function classify(text: string): NumberClass {
  if (!/[.eE]/.test(text)) {
    if (text === '-0') return floatClass(-0);
    if (/^[+-]?\d+$/.test(text)) {
      const n = BigInt(text);
      if (n >= I64_MIN && n <= I64_MAX) return intClass(n);
      if (/^\d+$/.test(text) && n <= U64_MAX) return { isInt: false, isUint: true, int: n, float: Number(n), invalid: false };
    }
  }
  if (!FLOAT.test(text)) return { isInt: false, isUint: false, int: 0n, float: 0, invalid: true };
  return floatClass(Number(text));
}

/** A JS number value as a number class: undefined for non-numbers. */
export function numberOf(value: unknown): NumberClass | undefined {
  if (value instanceof JsonNumber) return classify(value.text);
  if (typeof value === 'bigint') {
    if (value >= I64_MIN && value <= I64_MAX) return intClass(value);
    return classify(value.toString());
  }
  // A number is a float (integers are bigint or JsonNumber), as unserialize returns them.
  if (typeof value === 'number') return floatClass(value);
  return undefined;
}

/** The number as JSON writes it: integers as they are, floats via {@link formatFloat}. */
export function numberClassText(n: NumberClass): string {
  if (n.isInt || n.isUint) return n.int.toString();
  return formatFloat(n.float);
}

/** The shortest digits and decimal exponent of a finite non-zero float (`d.ddd × 10^exp`). */
function shortest(f: number): { digits: string; exp: number } {
  const [mantissa, expText] = Math.abs(f).toExponential().split('e');
  return { digits: mantissa.replace('.', ''), exp: Number(expText) };
}

/**
 * Format a finite float the way the reference JSON encoder does: shortest digits, plain notation
 * with ".0" for whole values below 1e16, a decimal fraction down to 1e-5, and scientific
 * notation such as 1e16 or 1.5e-7 otherwise.
 */
export function formatFloat(f: number): string {
  if (f === 0) return Object.is(f, -0) ? '-0.0' : '0.0';
  const sign = f < 0 ? '-' : '';
  const { digits, exp } = shortest(f);
  const length = digits.length;
  const kk = exp + 1;
  const k = kk - length;
  let out: string;
  if (k >= 0 && kk <= 16) out = digits + '0'.repeat(k) + '.0';
  else if (kk > 0 && kk <= 16) out = digits.slice(0, kk) + '.' + digits.slice(kk);
  else if (kk > -5 && kk <= 0) out = '0.' + '0'.repeat(-kk) + digits;
  else if (length === 1) out = digits + 'e' + String(kk - 1);
  else out = digits.slice(0, 1) + '.' + digits.slice(1) + 'e' + String(kk - 1);
  return sign + out;
}

/** A finite float in shortest plain decimal notation, never an exponent (Go's 'f', -1). */
export function plainFloat(f: number): string {
  if (f === 0) return Object.is(f, -0) ? '-0' : '0';
  const sign = f < 0 ? '-' : '';
  const { digits, exp } = shortest(f);
  const point = exp + 1;
  let out: string;
  if (point <= 0) out = '0.' + '0'.repeat(-point) + digits;
  else if (point >= digits.length) out = digits + '0'.repeat(point - digits.length);
  else out = digits.slice(0, point) + '.' + digits.slice(point);
  return sign + out;
}

/**
 * A value as compact JSON: object keys in order (sorted for a plain object), only quotes,
 * backslashes and control characters escaped. Throws for a value JSON can't hold.
 */
export function jsonText(value: unknown): string {
  const out: string[] = [];
  writeJson(out, value);
  return out.join('');
}

function writeJson(out: string[], value: unknown): void {
  if (value === null) {
    out.push('null');
    return;
  }
  if (typeof value === 'boolean') {
    out.push(value ? 'true' : 'false');
    return;
  }
  if (typeof value === 'string') {
    out.push(jsonString(value));
    return;
  }
  if (Array.isArray(value)) {
    out.push('[');
    value.forEach((item, i) => {
      if (i > 0) out.push(',');
      writeJson(out, item);
    });
    out.push(']');
    return;
  }
  if (value instanceof OrderedMap) {
    out.push('{');
    let first = true;
    for (const [key, item] of value.entries()) {
      if (!first) out.push(',');
      first = false;
      out.push(jsonString(key), ':');
      writeJson(out, item);
    }
    out.push('}');
    return;
  }
  const n = numberOf(value);
  if (n !== undefined) {
    if (n.invalid) throw new TypeError(`${String(value)} isn't a JSON number`);
    out.push(numberClassText(n));
    return;
  }
  if (isPlainObject(value)) {
    writeJson(out, sortedMap(value));
    return;
  }
  throw new TypeError(`a ${typeof value} can't be written as JSON`);
}

/** Whether a value is a plain object (not an array, map or number). */
export function isPlainObject(value: unknown): value is Record<string, unknown> {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return false;
  const proto = Object.getPrototypeOf(value) as unknown;
  return proto === Object.prototype || proto === null;
}

/** A plain object as an OrderedMap with its keys sorted by UTF-8 bytes (Go map order). */
export function sortedMap(value: Record<string, unknown>): OrderedMap {
  const m = new OrderedMap();
  for (const key of Object.keys(value).sort(compareKeys)) m.set(key, value[key]);
  return m;
}

function jsonString(s: string): string {
  let out = '"';
  for (const ch of s) {
    const code = ch.codePointAt(0)!;
    switch (ch) {
      case '"':
        out += '\\"';
        break;
      case '\\':
        out += '\\\\';
        break;
      case '\n':
        out += '\\n';
        break;
      case '\r':
        out += '\\r';
        break;
      case '\t':
        out += '\\t';
        break;
      case '\b':
        out += '\\b';
        break;
      case '\f':
        out += '\\f';
        break;
      default:
        out += code < 0x20 ? '\\u00' + code.toString(16).padStart(2, '0') : ch;
    }
  }
  return out + '"';
}
