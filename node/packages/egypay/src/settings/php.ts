import { isUtf8 } from 'node:buffer';
import { errConfig, type EgypayError } from '../gateway/errors.js';
import { OrderedMap, formatFloat, isPlainObject, numberOf, plainFloat, sortedMap } from './json.js';

/**
 * Serialize a value as PHP's serialize() would: strings (`s:<bytes>:"…";`), integers, floats,
 * booleans, null and arrays.
 *
 * It takes null, boolean, string, JsonNumber, bigint, number, arrays (a list), OrderedMap (keys
 * in order) and plain objects (keys sorted). A JSON number is an integer when it is a whole
 * number in the signed 64-bit range, a float otherwise; a bigint is an integer and a number a
 * float. Any other value, NaN or an infinity is a config error.
 */
export function serialize(value: unknown): string {
  const out: string[] = [];
  serializeInto(out, value);
  return out.join('');
}

function serializeInto(out: string[], value: unknown): void {
  if (value === null) {
    out.push('N;');
    return;
  }
  if (typeof value === 'boolean') {
    out.push(value ? 'b:1;' : 'b:0;');
    return;
  }
  if (typeof value === 'string') {
    serializeString(out, value);
    return;
  }
  if (Array.isArray(value)) {
    out.push(`a:${value.length}:{`);
    value.forEach((item, i) => {
      out.push(`i:${i};`);
      serializeInto(out, item);
    });
    out.push('}');
    return;
  }
  if (value instanceof OrderedMap) {
    out.push(`a:${value.size}:{`);
    for (const [key, item] of value.entries()) {
      serializeString(out, key);
      serializeInto(out, item);
    }
    out.push('}');
    return;
  }
  const n = numberOf(value);
  if (n !== undefined) {
    if (n.invalid) throw errConfig(`${String(value)} can't be serialized`);
    if (n.isInt) out.push(`i:${n.int};`);
    else out.push(`d:${plainFloat(n.float)};`);
    return;
  }
  if (isPlainObject(value)) {
    serializeInto(out, sortedMap(value));
    return;
  }
  throw errConfig(`a ${typeof value} can't be serialized`);
}

function serializeString(out: string[], s: string): void {
  out.push(`s:${Buffer.byteLength(s, 'utf8')}:"${s}";`);
}

/**
 * Unserialize a PHP serialize() string holding a scalar or an array of scalars and arrays. It
 * returns null, boolean, bigint (integers), number (floats), string, an array for an array whose
 * keys are 0..n-1 in order, and {@link OrderedMap} for any other array (keys as text, in order).
 *
 * Objects (O:, C:) and references are refused: unserializing them is how PHP object injection
 * works, and a settings value never needs one. Malformed input, trailing bytes, invalid UTF-8 or
 * arrays nested deeper than 32 are config errors as well. Lengths and offsets are in bytes.
 */
export function unserialize(input: string): unknown {
  const p = new PhpParser(Buffer.from(input, 'utf8'));
  const value = p.value();
  if (p.at !== p.bytes.length) throw p.error('trailing data');
  return value;
}

const I64_MIN = -(2n ** 63n);
const I64_MAX = 2n ** 63n - 1n;
const FLOAT = /^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/;
const SPECIAL = /^[+-]?(?:inf|infinity|nan)$/i;

/** A decimal float parser's view of text (digits, a point, an exponent, inf, nan). */
function parseFloat(text: string): number | undefined {
  if (/[_xXpP]/.test(text)) return undefined;
  if (FLOAT.test(text)) return Number(text);
  if (SPECIAL.test(text)) return /nan/i.test(text) ? NaN : text.startsWith('-') ? -Infinity : Infinity;
  return undefined;
}

class PhpParser {
  at = 0;
  depth = 0;
  constructor(readonly bytes: Buffer) {}

  error(what: string): EgypayError {
    return errConfig(`invalid PHP serialized value at byte ${this.at}: ${what}`);
  }

  expect(c: string): void {
    if (this.at < this.bytes.length && this.bytes[this.at] === c.charCodeAt(0)) {
      this.at++;
      return;
    }
    throw this.error(`expected \`${c}\``);
  }

  until(end: string): string {
    const start = this.at;
    const i = this.bytes.indexOf(end.charCodeAt(0), start);
    if (i < 0) throw this.error(`missing \`${end}\``);
    this.at = i + 1;
    const slice = this.bytes.subarray(start, i);
    if (!isUtf8(slice)) throw this.error('not UTF-8');
    return slice.toString('utf8');
  }

  integer(end: string): bigint {
    const text = this.until(end);
    if (/^[+-]?\d+$/.test(text)) {
      const n = BigInt(text);
      if (n >= I64_MIN && n <= I64_MAX) return n;
    }
    throw this.error(`\`${text}\` is not an integer`);
  }

  value(): unknown {
    if (this.at >= this.bytes.length) throw this.error('unexpected end');
    const tag = String.fromCharCode(this.bytes[this.at]);
    this.at++;
    switch (tag) {
      case 'N':
        this.expect(';');
        return null;
      case 'b': {
        this.expect(':');
        const n = this.integer(';');
        if (n === 0n) return false;
        if (n === 1n) return true;
        throw this.error('a boolean is 0 or 1');
      }
      case 'i':
        this.expect(':');
        return this.integer(';');
      case 'd': {
        this.expect(':');
        const text = this.until(';');
        const f = parseFloat(text);
        if (f === undefined) throw this.error(`\`${text}\` is not a float`);
        if (!Number.isFinite(f)) throw this.error("a float that JSON can't hold");
        return f;
      }
      case 's': {
        this.expect(':');
        const length = this.integer(':');
        if (length < 0n) throw this.error('negative string length');
        this.expect('"');
        if (length > BigInt(this.bytes.length - this.at)) throw this.error('string longer than the input');
        const end = this.at + Number(length);
        const slice = this.bytes.subarray(this.at, end);
        if (!isUtf8(slice)) throw this.error('string is not UTF-8');
        this.at = end;
        this.expect('"');
        this.expect(';');
        return slice.toString('utf8');
      }
      case 'a': {
        this.depth++;
        if (this.depth > 32) throw this.error('nested too deeply');
        this.expect(':');
        const count = this.integer(':');
        if (count < 0n) throw this.error('negative array length');
        this.expect('{');
        const entries: [string, unknown][] = [];
        for (let i = 0n; i < count; i++) {
          const k = this.value();
          let key: string;
          if (typeof k === 'bigint') key = k.toString();
          else if (typeof k === 'number') key = formatFloat(k);
          else if (typeof k === 'string') key = k;
          else throw this.error('array keys are integers or strings');
          entries.push([key, this.value()]);
        }
        this.expect('}');
        this.depth--;
        if (entries.every(([key], i) => key === String(i))) return entries.map(([, v]) => v);
        // A repeated key keeps its first position and its last value.
        const m = new OrderedMap();
        for (const [key, v] of entries) m.set(key, v);
        return m;
      }
      case 'O':
      case 'C':
      case 'r':
      case 'R':
      case 'E':
        throw this.error('objects and references are refused');
    }
    throw this.error(`unknown type \`${tag}\``);
  }
}
