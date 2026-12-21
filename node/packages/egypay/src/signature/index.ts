/** The digests, encodings and constant-time comparisons drivers sign and verify with. */
import { createHash, createHmac, timingSafeEqual } from 'node:crypto';

type Bytes = Uint8Array | string;
const b = (v: Bytes): Buffer => (typeof v === 'string' ? Buffer.from(v, 'utf8') : Buffer.from(v));

const mac = (algorithm: string, key: Bytes, message: Bytes): Buffer =>
  createHmac(algorithm, b(key)).update(b(message)).digest();

export const hmacSha256 = (key: Bytes, message: Bytes): Buffer => mac('sha256', key, message);
export const hmacSha256Hex = (key: Bytes, message: Bytes): string => hmacSha256(key, message).toString('hex');
export const hmacSha256Base64 = (key: Bytes, message: Bytes): string => hmacSha256(key, message).toString('base64');
export const hmacSha512Hex = (key: Bytes, message: Bytes): string => mac('sha512', key, message).toString('hex');
export const hmacSha3512Hex = (key: Bytes, message: Bytes): string => mac('sha3-512', key, message).toString('hex');
export const sha256Hex = (message: Bytes): string => createHash('sha256').update(b(message)).digest('hex');

/** Byte-equal in constant time (for equal lengths). */
export function constantTimeEq(a: Bytes, c: Bytes): boolean {
  const left = b(a);
  const right = b(c);
  return left.length === right.length && timingSafeEqual(left, right);
}

/** Hex digests equal, case- and whitespace-insensitive; an empty received value never matches. */
export function hexEq(expected: string, received: string): boolean {
  const e = expected.trim().toLowerCase();
  const r = received.trim().toLowerCase();
  return r !== '' && constantTimeEq(e, r);
}

/** Exact equality (received trimmed); an empty received value never matches. */
export function exactEq(expected: string, received: string): boolean {
  const r = received.trim();
  return r !== '' && constantTimeEq(expected, r);
}

const isAlnum = (c: number) => (c >= 0x30 && c <= 0x39) || (c >= 0x61 && c <= 0x7a) || (c >= 0x41 && c <= 0x5a);
const hex2 = (c: number) => '%' + c.toString(16).toUpperCase().padStart(2, '0');

/** RFC 3986 percent-encoding of the UTF-8 bytes (unreserved characters kept). */
export function rfc3986(value: string): string {
  let out = '';
  for (const c of Buffer.from(value, 'utf8')) {
    out += isAlnum(c) || c === 0x2d || c === 0x5f || c === 0x2e || c === 0x7e ? String.fromCharCode(c) : hex2(c);
  }
  return out;
}

/** PHP's urlencode(): spaces as '+', `-_.` and alphanumerics kept. */
export function phpUrlEncode(value: string): string {
  let out = '';
  for (const c of Buffer.from(value, 'utf8')) {
    if (isAlnum(c) || c === 0x2d || c === 0x5f || c === 0x2e) out += String.fromCharCode(c);
    else if (c === 0x20) out += '+';
    else out += hex2(c);
  }
  return out;
}
