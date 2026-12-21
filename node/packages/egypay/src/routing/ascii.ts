/**
 * Case handling is ASCII-only, like the reference: codes and method names are ASCII, and a
 * non-ASCII letter never folds into one. Also the small set helpers the routing files share.
 */
import { compareKeys } from '../gateway/json.js';

/** ASCII upper case. */
export function asciiUpper(s: string): string {
  return s.replace(/[a-z]+/g, (m) => m.toUpperCase());
}

/** ASCII lower case. */
export function asciiLower(s: string): string {
  return s.replace(/[A-Z]+/g, (m) => m.toLowerCase());
}

/** ASCII case-insensitive equality. */
export function asciiEqualFold(a: string, b: string): boolean {
  return a.length === b.length && asciiLower(a) === asciiLower(b);
}

/** Go's strings.TrimSpace for ASCII and Unicode white space. */
export function trimSpace(s: string): string {
  return s.trim();
}

/** Sorts strings in place by their UTF-8 bytes. */
export function sortStrings(items: string[]): void {
  items.sort(compareKeys);
}

/** Items sorted by their UTF-8 bytes and de-duplicated (a new array). */
export function sortedSet(items: readonly string[]): string[] {
  const out = [...items];
  sortStrings(out);
  return out.filter((item, i) => i === 0 || item !== out[i - 1]);
}

/** Whether list holds item. */
export function contains(list: readonly string[] | null | undefined, item: string): boolean {
  return list != null && list.includes(item);
}

/** Whether an object has its own key (never the prototype's). */
export function hasKey(o: object | null | undefined, key: string): boolean {
  return o != null && Object.prototype.hasOwnProperty.call(o, key);
}

/** An empty dictionary without a prototype (safe for any key). */
export function dict<T>(): Record<string, T> {
  return Object.create(null) as Record<string, T>;
}

/** The byte length of a string as UTF-8. */
export function byteLength(s: string): number {
  return Buffer.byteLength(s, 'utf8');
}

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);

/** Go's strconv.ParseInt(text, 10, 64): an optional sign and ASCII digits, in range. */
export function parseInt64(text: string): bigint | undefined {
  if (!/^[+-]?[0-9]+$/.test(text)) return undefined;
  const v = BigInt(text);
  return v > I64_MAX || v < I64_MIN ? undefined : v;
}

/** Go's strconv.ParseUint(text, 10, bits). */
export function parseUint(text: string, bits: number): bigint | undefined {
  if (!/^[0-9]+$/.test(text)) return undefined;
  const v = BigInt(text);
  return v >= 1n << BigInt(bits) ? undefined : v;
}
