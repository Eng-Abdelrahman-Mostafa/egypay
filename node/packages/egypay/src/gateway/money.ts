import { errInvalidRequest } from './errors.js';
import { JsonNumber, isObject, numberText } from './json.js';

/** An ISO 4217 code, upper case. */
export type Currency = string;

const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);

/** Money in minor units of a currency. Never a float. */
export interface Money {
  readonly minor: bigint;
  readonly currency: Currency;
}

/** Money from minor units (number, bigint or decimal text). */
export function money(minor: bigint | number | string, currency: Currency): Money {
  return { minor: BigInt(minor), currency };
}

/** EGP money from piasters. */
export function egp(piasters: bigint | number): Money {
  return money(piasters, 'EGP');
}

/** A currency code, validated (three ASCII letters) and upper-cased. */
export function parseCurrency(code: string): Currency {
  const trimmed = code.trim();
  if (!/^[A-Za-z]{3}$/.test(trimmed)) {
    throw errInvalidRequest(`\`${code}\` is not an ISO 4217 currency code`);
  }
  return trimmed.toUpperCase();
}

/** The currency's minor-unit exponent. */
export function currencyExponent(currency: Currency): number {
  switch (currency) {
    case 'BHD':
    case 'IQD':
    case 'JOD':
    case 'KWD':
    case 'LYD':
    case 'OMR':
    case 'TND':
      return 3;
    case 'BIF':
    case 'CLP':
    case 'DJF':
    case 'GNF':
    case 'ISK':
    case 'JPY':
    case 'KMF':
    case 'KRW':
    case 'PYG':
    case 'RWF':
    case 'UGX':
    case 'VND':
    case 'VUV':
    case 'XAF':
    case 'XOF':
    case 'XPF':
      return 0;
  }
  return 2;
}

const numerics: Record<string, number> = {
  EGP: 818,
  USD: 840,
  EUR: 978,
  GBP: 826,
  SAR: 682,
  AED: 784,
  KWD: 414,
  QAR: 634,
  OMR: 512,
  BHD: 48,
  JOD: 400,
};

/** The ISO 4217 numeric code, for the currencies providers ask it of. */
export function currencyNumeric(currency: Currency): number | undefined {
  return numerics[currency];
}

/** The currency of a numeric code. */
export function currencyFromNumeric(numeric: number): Currency | undefined {
  for (const [code, n] of Object.entries(numerics)) if (n === numeric) return code;
  return undefined;
}

function pow10(exponent: number): bigint {
  return 10n ** BigInt(exponent);
}

/** A decimal major-unit amount in minor units. Never rounds: too many decimals is invalid. */
export function moneyFromDecimal(amount: string, currency: Currency): Money {
  const invalid = () => errInvalidRequest(`\`${amount}\` is not a valid ${currency} amount`);
  let text = amount.trim();
  let negative = false;
  if (text.startsWith('-')) {
    negative = true;
    text = text.slice(1);
  }
  const dot = text.indexOf('.');
  const whole = dot === -1 ? text : text.slice(0, dot);
  const fraction = dot === -1 ? '' : text.slice(dot + 1);
  const digits = (s: string) => /^[0-9]*$/.test(s);
  if ((whole === '' && fraction === '') || !digits(whole) || !digits(fraction)) throw invalid();
  const exponent = currencyExponent(currency);
  const trimmed = fraction.replace(/0+$/, '');
  if (trimmed.length > exponent) throw invalid();
  const padded = trimmed + '0'.repeat(exponent - trimmed.length);
  const w = whole === '' ? 0n : BigInt(whole);
  const f = padded === '' ? 0n : BigInt(padded);
  const minor = w * pow10(exponent) + f;
  if (w > I64_MAX || f > I64_MAX || minor > I64_MAX) throw invalid();
  return { minor: negative ? -minor : minor, currency };
}

/** A provider's major-unit JSON amount (string or number) in minor units. */
export function moneyFromJsonMajor(value: unknown, currency: Currency): Money {
  if (typeof value === 'string') return moneyFromDecimal(value, currency);
  if (value instanceof JsonNumber) return moneyFromDecimal(value.text, currency);
  if (typeof value === 'number') return moneyFromDecimal(floatText(value), currency);
  if (typeof value === 'bigint') return moneyFromDecimal(value.toString(), currency);
  throw errInvalidRequest(`\`${String(value)}\` is not an amount`);
}

/** A float's shortest text in plain decimal notation (no exponent). */
export function floatText(value: number): string {
  const s = numberText(new JsonNumber(String(value)));
  if (s.includes('e')) {
    if (Math.abs(value) >= 1) return BigInt(Math.trunc(value)).toString();
    return value.toFixed(20).replace(/0+$/, '');
  }
  return s.endsWith('.0') ? s.slice(0, -2) : s;
}

/** The decimal text of an amount (`100.50`). */
export function moneyDecimal(m: Money): string {
  const exponent = currencyExponent(m.currency);
  const negative = m.minor < 0n;
  const abs = negative ? -m.minor : m.minor;
  const sign = negative ? '-' : '';
  if (exponent === 0) return sign + abs.toString();
  const scale = pow10(exponent);
  return `${sign}${abs / scale}.${(abs % scale).toString().padStart(exponent, '0')}`;
}

/** `100.50 EGP`. */
export function moneyString(m: Money): string {
  return `${moneyDecimal(m)} ${m.currency}`;
}

/** Add two amounts of one currency. */
export function moneyAdd(a: Money, b: Money): Money {
  if (a.currency !== b.currency) throw errInvalidRequest(`cannot combine ${a.currency} with ${b.currency}`);
  const sum = a.minor + b.minor;
  if (sum > I64_MAX || sum < I64_MIN) throw errInvalidRequest('amount overflow');
  return { minor: sum, currency: a.currency };
}

/** Subtract two amounts of one currency. */
export function moneySub(a: Money, b: Money): Money {
  return moneyAdd(a, { minor: -b.minor, currency: b.currency });
}

/** Money from its JSON form `{"minor": "100" | 100, "currency": "EGP"}`. */
export function moneyFromJson(value: unknown): Money {
  if (!isObject(value)) throw errInvalidRequest('money must be an object');
  const minor = value.minor;
  let m: bigint;
  if (typeof minor === 'string') m = BigInt(minor.trim());
  else if (minor instanceof JsonNumber) {
    const b = minor.toBigInt();
    if (b === undefined) throw errInvalidRequest(`money minor ${minor.text} is not an integer`);
    m = b;
  } else if (typeof minor === 'number' || typeof minor === 'bigint') m = BigInt(minor);
  else throw errInvalidRequest('money needs minor');
  const currency = value.currency;
  if (typeof currency !== 'string') throw errInvalidRequest('money needs currency');
  return { minor: m, currency: parseCurrency(currency) };
}

/** Whether a value looks like money. */
export function isMoney(value: unknown): value is Money {
  return (
    typeof value === 'object' &&
    value !== null &&
    typeof (value as Money).minor === 'bigint' &&
    typeof (value as Money).currency === 'string'
  );
}
