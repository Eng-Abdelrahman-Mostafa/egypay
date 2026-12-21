import { REDACTED } from './config.js';
import { JsonNumber, isObject } from './json.js';

const sensitiveKeys = [
  'authorization', 'apikey', 'secretkey', 'secret', 'hmac', 'hmacsecret', 'password',
  'apipassword', 'token', 'authtoken', 'paymenttoken', 'clientsecret', 'securekey', 'serverkey',
  'privatekey', 'publickey', 'cvv', 'cvc', 'cardnumber', 'pan', 'cardtoken', 'carddatatoken',
  'vendorkey', 'providerkey', 'signature', 'securehash', 'messagesignature', 'hashkey', 'hash',
  'sha512', 'xkashiersignature', 'myfatoorahsignature',
];

function normalizedKey(key: string): string {
  let out = '';
  for (const ch of key) {
    if (ch === '_' || ch === '-') continue;
    out += ch.toLowerCase();
  }
  return out;
}

/** Whether a key's value is always redacted (compared lower case without `_` and `-`). */
export function isSensitiveKey(key: string): boolean {
  return sensitiveKeys.includes(normalizedKey(key));
}

/** A JSON value with sensitive keys' values and every secret inside strings redacted. */
export function redactedValue(value: unknown, secrets: string[]): unknown {
  if (Array.isArray(value)) return value.map((item) => redactedValue(item, secrets));
  if (typeof value === 'string') return redactText(value, secrets);
  if (value instanceof JsonNumber) return value;
  if (isObject(value)) {
    const out: Record<string, unknown> = {};
    for (const [key, entry] of Object.entries(value)) {
      out[key] = isSensitiveKey(key) && entry !== null && entry !== undefined ? REDACTED : redactedValue(entry, secrets);
    }
    return out;
  }
  return value;
}

/** A text with every secret (four characters or more) replaced. */
export function redactText(text: string, secrets: string[]): string {
  for (const secret of secrets) {
    if (Buffer.byteLength(secret, 'utf8') >= 4 && text.includes(secret)) text = text.split(secret).join(REDACTED);
  }
  return text;
}
