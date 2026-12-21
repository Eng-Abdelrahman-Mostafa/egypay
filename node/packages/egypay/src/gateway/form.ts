/** One query or form parameter. */
export interface QueryPair {
  name: string;
  value: string;
}

export const pair = (name: string, value: string): QueryPair => ({ name, value });

const isHex = (c: number) => (c >= 0x30 && c <= 0x39) || (c >= 0x61 && c <= 0x66) || (c >= 0x41 && c <= 0x46);

/** Decode one form component: '+' is a space; bad escapes are kept as is (WHATWG). */
export function formDecode(s: string): string {
  const bytes = Buffer.from(s.replaceAll('+', ' '), 'utf8');
  const out: number[] = [];
  for (let i = 0; i < bytes.length; i++) {
    const c = bytes[i];
    if (c === 0x25 && i + 2 < bytes.length && isHex(bytes[i + 1]) && isHex(bytes[i + 2])) {
      out.push(parseInt(String.fromCharCode(bytes[i + 1], bytes[i + 2]), 16));
      i += 2;
      continue;
    }
    out.push(c);
  }
  return Buffer.from(out).toString('utf8');
}

/** application/x-www-form-urlencoded pairs, in order. */
export function parseForm(text: string): QueryPair[] {
  const out: QueryPair[] = [];
  for (const part of text.split('&')) {
    if (part === '') continue;
    const eq = part.indexOf('=');
    const name = eq === -1 ? part : part.slice(0, eq);
    const value = eq === -1 ? '' : part.slice(eq + 1);
    out.push({ name: formDecode(name), value: formDecode(value) });
  }
  return out;
}

function formEncode(s: string): string {
  let out = '';
  for (const c of Buffer.from(s, 'utf8')) {
    if (
      (c >= 0x61 && c <= 0x7a) ||
      (c >= 0x41 && c <= 0x5a) ||
      (c >= 0x30 && c <= 0x39) ||
      c === 0x2d ||
      c === 0x2e ||
      c === 0x5f ||
      c === 0x2a
    ) {
      out += String.fromCharCode(c);
    } else if (c === 0x20) {
      out += '+';
    } else {
      out += '%' + c.toString(16).toUpperCase().padStart(2, '0');
    }
  }
  return out;
}

/** Encode ordered pairs as application/x-www-form-urlencoded (spaces as '+'). */
export function encodeForm(pairs: QueryPair[]): string {
  return pairs.map((p) => formEncode(p.name) + '=' + formEncode(p.value)).join('&');
}
