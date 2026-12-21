/**
 * Converts amounts between currencies: exact rates, one rounding, locked quotes and refund
 * shares.
 *
 * A payment is priced in its base currency (the intent's amount) and may be charged in another
 * presentment currency (the attempt's amount). The conversion is exact rational arithmetic with a
 * single rounding at the end:
 *
 *     exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
 *     result = round(exact / step, rounding) × step
 *
 * rate / per is the number of `to` units per `from` unit, kept as two decimal strings so a rate
 * like 1 USD = 48.25 EGP (EGP → USD: rate "1", per "48.25") stays exact. step is the gateway's
 * granularity for that currency (1 unless the gateway documents otherwise). The result must be at
 * least one minor unit: a positive amount that converts to nothing is an error
 * (amount_too_small), never a free payment.
 */
import type { Ctx } from '../gateway/ctx.js';
import { EgypayError, errConfig, errFx } from '../gateway/errors.js';
import { currencyExponent, parseCurrency, type Currency, type Money } from '../gateway/money.js';

/** How the one rounding of a conversion rounds. */
export const Rounding = {
  /** To the nearest; ties away from zero (the default; PHP's round()). */
  HalfUp: 'half_up',
  /** To the nearest; ties toward zero. */
  HalfDown: 'half_down',
  /** To the nearest; ties to the even neighbour (banker's rounding). */
  HalfEven: 'half_even',
  /** Away from zero. */
  Up: 'up',
  /** Toward zero. */
  Down: 'down',
  /** Toward positive infinity. */
  Ceiling: 'ceiling',
  /** Toward negative infinity. */
  Floor: 'floor',
  /** No rounding allowed: an inexact result is an error (rounding_necessary). */
  Unnecessary: 'unnecessary',
} as const;
export type Rounding = (typeof Rounding)[keyof typeof Rounding];

const roundings: readonly string[] = Object.values(Rounding);

/** Whether text is a rounding mode's exact wire name. */
export function isRounding(text: unknown): text is Rounding {
  return typeof text === 'string' && roundings.includes(text);
}

/** Go's strings.TrimSpace. */
function trimSpace(s: string): string {
  const ws = '[\\t\\n\\v\\f\\r \\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000]+';
  return s.replace(new RegExp('^' + ws), '').replace(new RegExp(ws + '$'), '');
}

/** Parse a wire name (surrounding whitespace ignored); an unknown name is a config error. */
export function parseRounding(text: string): Rounding {
  const t = trimSpace(text);
  if (!isRounding(t)) throw errConfig(`unknown rounding mode \`${t}\``);
  return t;
}

/** A rounding mode from a JSON value: the exact wire names only. */
export function roundingFromJson(value: unknown): Rounding {
  if (!isRounding(value)) throw errConfig(`unknown rounding mode \`${String(value)}\``);
  return value;
}

/** The FX error codes, shared with the other ports and the conformance vectors. */
export const FxCode = {
  /** A positive amount converted to less than one minor unit. */
  AmountTooSmall: 'amount_too_small',
  /** Unnecessary rounding and the result is inexact. */
  RoundingNecessary: 'rounding_necessary',
  /** A rate or per that isn't a positive decimal. */
  InvalidRate: 'invalid_rate',
  /** The rate's currencies don't match the conversion. */
  CurrencyMismatch: 'currency_mismatch',
  /** The refund would exceed the base total. */
  RefundExceedsPaid: 'refund_exceeds_paid',
  /** No rate for the pair. */
  RateNotFound: 'rate_not_found',
  /** The numbers are too large to convert exactly. */
  Overflow: 'overflow',
} as const;
export type FxCode = (typeof FxCode)[keyof typeof FxCode];

/** Why a conversion or a refund share could not be computed. */
export class FxError extends Error {
  constructor(readonly code: FxCode) {
    super(code);
    this.name = 'FxError';
  }

  /** The error as egypay's fx error (code fx with this FX code). */
  gateway(): EgypayError {
    return errFx(this.code);
  }
}

const fail = (code: FxCode): never => {
  throw new FxError(code);
};

// ---- exact arithmetic ----------------------------------------------------------------------
// The arithmetic mirrors the reference's 128-bit checked integers: any intermediate value
// outside that range is an overflow.

const MAX_I128 = 2n ** 127n - 1n;
const MIN_I128 = -(2n ** 127n);
const I64_MAX = 2n ** 63n - 1n;
const I64_MIN = -(2n ** 63n);

const inI128 = (v: bigint) => v <= MAX_I128 && v >= MIN_I128;

function checkedMul(a: bigint, b: bigint): bigint {
  const out = a * b;
  if (!inI128(out)) fail(FxCode.Overflow);
  return out;
}

function pow10(exponent: number): bigint {
  if (exponent > 38) fail(FxCode.Overflow);
  return 10n ** BigInt(exponent);
}

interface Decimal {
  mantissa: bigint;
  scale: number;
}

/** -?digits[.digits] (either side may be empty, not both). */
function parseDecimal(input: string): Decimal | undefined {
  let text = trimSpace(input);
  let negative = false;
  if (text.startsWith('-')) {
    negative = true;
    text = text.slice(1);
  }
  const dot = text.indexOf('.');
  const whole = dot === -1 ? text : text.slice(0, dot);
  const fraction = dot === -1 ? '' : text.slice(dot + 1);
  if (whole === '' && fraction === '') return undefined;
  let mantissa = 0n;
  for (const c of whole + fraction) {
    if (c < '0' || c > '9') return undefined;
    mantissa = mantissa * 10n + BigInt(c.charCodeAt(0) - 48);
    if (!inI128(mantissa)) return undefined;
  }
  return { mantissa: negative ? -mantissa : mantissa, scale: fraction.length };
}

const abs = (v: bigint) => (v < 0n ? -v : v);

function gcd(a: bigint, b: bigint): bigint {
  let x = abs(a);
  let y = abs(b);
  while (y !== 0n) [x, y] = [y, x % y];
  return x === 0n ? 1n : x;
}

interface Frac {
  n: bigint;
  d: bigint;
}

function reduce(n: bigint, d: bigint): Frac {
  const g = gcd(n, d);
  let rn = n / g;
  let rd = d / g;
  if (rd < 0n) {
    rn = -rn;
    rd = -rd;
  }
  return { n: rn, d: rd };
}

/** Multiply two reduced fractions, reducing crosswise first to stay in range. */
function mulFrac(a: Frac, b: Frac): Frac {
  const g1 = gcd(a.n, b.d);
  const g2 = gcd(b.n, a.d);
  const n = checkedMul(a.n / g1, b.n / g2);
  const d = checkedMul(a.d / g2, b.d / g1);
  return reduce(n, d);
}

/** Round numerator / denominator (denominator > 0) to an integer. */
function round(numerator: bigint, denominator: bigint, mode: Rounding): bigint {
  // Euclidean division: the quotient is the floor.
  let quotient = numerator / denominator;
  let remainder = numerator % denominator;
  if (remainder < 0n) {
    quotient -= 1n;
    remainder += denominator;
  }
  if (remainder === 0n) return quotient;
  const negative = numerator < 0n;
  const ceiling = quotient + 1n;
  const towardZero = negative ? ceiling : quotient;
  const away = negative ? quotient : ceiling;
  const twice = remainder * 2n;
  const half = twice < denominator ? -1 : twice > denominator ? 1 : 0;
  switch (mode) {
    case Rounding.Floor:
      return quotient;
    case Rounding.Ceiling:
      return ceiling;
    case Rounding.Down:
      return towardZero;
    case Rounding.Up:
      return away;
    case Rounding.Unnecessary:
      return fail(FxCode.RoundingNecessary);
  }
  if (half < 0) return quotient;
  if (half > 0) return ceiling;
  switch (mode) {
    case Rounding.HalfUp:
      return away;
    case Rounding.HalfDown:
      return towardZero;
  }
  return (quotient & 1n) === 0n ? quotient : ceiling;
}

// ---- rates ---------------------------------------------------------------------------------

/** An exchange rate: rate / per units of `to` per unit of `from`, as exact decimal strings. */
export interface Rate {
  /** The currency converted from. */
  from: Currency;
  /** The currency converted to. */
  to: Currency;
  /** The units of `to`… */
  rate: string;
  /** …per this many units of `from`. */
  per: string;
  /**
   * The day the rate applies to (YYYY-MM-DD), when the source says. Unknown is absent (Go's
   * omitempty); null is accepted as unknown too.
   */
  on?: string | null;
  /** Where it came from (static, a provider name). */
  provider: string;
}

/** rate / per, reduced; invalid_rate when either isn't a positive decimal. */
function ratio(r: Rate): Frac {
  const rate = parseDecimal(r.rate);
  const per = parseDecimal(r.per);
  if (rate === undefined || per === undefined || rate.mantissa <= 0n || per.mantissa <= 0n) {
    return fail(FxCode.InvalidRate);
  }
  // rate.m / 10^rs ÷ (per.m / 10^ps) = rate.m × 10^ps / (per.m × 10^rs)
  const ps = pow10(per.scale);
  const rs = pow10(rate.scale);
  return reduce(checkedMul(rate.mantissa, ps), checkedMul(per.mantissa, rs));
}

/** rate units of `to` per `per` units of `from` (provider "static"); invalid_rate when either isn't a positive decimal. */
export function newRate(from: Currency, to: Currency, rate: string, per: string): Rate {
  const r: Rate = { from, to, rate, per, provider: 'static' };
  ratio(r);
  return r;
}

/** The identity rate of a currency. */
export function identityRate(currency: Currency): Rate {
  return { from: currency, to: currency, rate: '1', per: '1', provider: 'identity' };
}

/** The same rate the other way round (exact: rate and per swap). */
export function rateInverse(r: Rate): Rate {
  const out: Rate = { from: r.to, to: r.from, rate: r.per, per: r.rate, provider: r.provider };
  if (r.on !== undefined && r.on !== null) out.on = r.on;
  return out;
}

/** The rate with a provider name. */
export function rateWithProvider(r: Rate, provider: string): Rate {
  return { ...r, provider };
}

/** The rate with the day it applies to. */
export function rateWithDay(r: Rate, day: string): Rate {
  return { ...r, on: day };
}

/** A rate from its JSON form (`on` and `provider` optional); currencies are validated. */
export function rateFromJson(value: unknown): Rate {
  const v = (typeof value === 'object' && value !== null ? value : {}) as Record<string, unknown>;
  const s = (k: string) => (typeof v[k] === 'string' ? (v[k] as string) : '');
  const out: Rate = {
    from: typeof v.from === 'string' ? parseCurrency(v.from) : '',
    to: typeof v.to === 'string' ? parseCurrency(v.to) : '',
    rate: s('rate'),
    per: s('per'),
    provider: s('provider'),
  };
  if (typeof v.on === 'string') out.on = v.on;
  return out;
}

function toInt64(v: bigint): bigint {
  if (v > I64_MAX || v < I64_MIN) fail(FxCode.Overflow);
  return v;
}

/**
 * Convert base with rate into rate.to, rounding once to a multiple of step (the gateway's
 * granularity, at least 1), with an optional markup in basis points applied before the rounding.
 *
 * Throws {@link FxError}: currency_mismatch (the rate isn't from the base currency),
 * invalid_rate, rounding_necessary, amount_too_small (a positive amount that rounds to zero),
 * overflow.
 */
export function convert(base: Money, rate: Rate, rounding: Rounding, markupBps: number, step: bigint): Money {
  if (rate.from !== base.currency) fail(FxCode.CurrencyMismatch);
  const r: Frac = rate.from === rate.to && rate.rate === rate.per ? { n: 1n, d: 1n } : ratio(rate);
  const shift = currencyExponent(rate.to) - currencyExponent(base.currency);
  const power = pow10(Math.abs(shift));
  const scale: Frac = shift < 0 ? { n: 1n, d: power } : { n: power, d: 1n };
  const markup = reduce(10_000n + BigInt(markupBps), 10_000n);
  const s = step < 1n ? 1n : step;
  let exact: Frac = { n: base.minor, d: 1n };
  for (const factor of [r, scale, markup, { n: 1n, d: s }]) exact = mulFrac(exact, factor);
  const units = round(exact.n, exact.d, rounding);
  const minor = checkedMul(units, s);
  if (base.minor > 0n && minor < 1n) fail(FxCode.AmountTooSmall);
  return { minor: toInt64(minor), currency: rate.to };
}

/**
 * Round an amount already in its currency to a multiple of step (half up). Used for surcharged
 * totals in a currency whose gateway takes only multiples of a step.
 */
export function roundToStep(amount: Money, step: bigint): Money {
  const s = step < 1n ? 1n : step;
  if (amount.minor % s === 0n) return amount;
  const minor = round(amount.minor, s, Rounding.HalfUp) * s;
  return { minor: minor > I64_MAX || minor < I64_MIN ? amount.minor : minor, currency: amount.currency };
}

/**
 * The presentment share of a refund given in the base currency, rounded cumulatively so many
 * small refunds never exceed the presentment total and the refund that completes the base total
 * refunds exactly the remainder:
 *
 *     cumulative_after   = round_half_up((base_refunded_before + base_refund) × presentment_total / base_total)
 *     presentment_refund = cumulative_after − presentment_refunded_before
 *
 * Throws {@link FxError}: currency_mismatch (the refund or the refunded amounts aren't in the
 * quote's currencies), refund_exceeds_paid, overflow.
 */
export function refundShare(
  baseTotal: Money,
  presentmentTotal: Money,
  baseRefund: Money,
  baseRefundedBefore: Money,
  presentmentRefundedBefore: Money,
): Money {
  if (
    baseRefund.currency !== baseTotal.currency ||
    baseRefundedBefore.currency !== baseTotal.currency ||
    presentmentRefundedBefore.currency !== presentmentTotal.currency
  ) {
    fail(FxCode.CurrencyMismatch);
  }
  const after = baseRefundedBefore.minor + baseRefund.minor;
  if (baseRefund.minor <= 0n || after > baseTotal.minor || baseTotal.minor <= 0n) fail(FxCode.RefundExceedsPaid);
  const product = checkedMul(after, presentmentTotal.minor);
  const cumulative = round(product, baseTotal.minor, Rounding.HalfUp);
  const share = cumulative - presentmentRefundedBefore.minor;
  if (share < 0n) fail(FxCode.RefundExceedsPaid);
  return { minor: toInt64(share), currency: presentmentTotal.currency };
}

// ---- rate sources --------------------------------------------------------------------------

/**
 * Where exchange rates come from. `on` is the UTC day the quote is made (YYYY-MM-DD); a source
 * returns its latest rate on or before it. Null means it has no rate for the pair.
 */
export interface RateSource {
  rate(ctx: Ctx, from: Currency, to: Currency, on: string): Promise<Rate | null> | Rate | null;
}

/** Rates set in code or configuration. A pair is found directly or inverted exactly. */
export class StaticRates implements RateSource {
  readonly #rates: Rate[] = [];

  /** Add a rate. */
  with(rate: Rate): this {
    this.#rates.push(rate);
    return this;
  }

  /** The rate for a pair, without I/O: the identity, the latest direct rate, else the latest reverse rate inverted. */
  find(from: Currency, to: Currency): Rate | null {
    if (from === to) return identityRate(from);
    for (let i = this.#rates.length - 1; i >= 0; i--) {
      const r = this.#rates[i];
      if (r.from === from && r.to === to) return { ...r };
    }
    for (let i = this.#rates.length - 1; i >= 0; i--) {
      const r = this.#rates[i];
      if (r.from === to && r.to === from) return rateInverse(r);
    }
    return null;
  }

  /** Every rate. */
  rates(): Rate[] {
    return [...this.#rates];
  }

  rate(_ctx: Ctx, from: Currency, to: Currency, _on: string): Rate | null {
    return this.find(from, to);
  }
}

/** An empty set of rates. */
export function newStaticRates(): StaticRates {
  return new StaticRates();
}

function cut(s: string, sep: string): [string, string] | undefined {
  const i = s.indexOf(sep);
  return i === -1 ? undefined : [s.slice(0, i), s.slice(i + sep.length)];
}

/** Parse EGYPAY_FX_RATES-style text: `EGP:USD=1/48.25,EGP:SAR=1/13.10` (from:to=rate/per, /per optional). */
export function parseStaticRates(text: string): StaticRates {
  const rates = new StaticRates();
  for (const raw of text.split(',')) {
    const entry = trimSpace(raw);
    if (entry === '') continue;
    const malformed = () => errConfig(`malformed exchange rate \`${entry}\``);
    const pairValue = cut(entry, '=');
    if (!pairValue) throw malformed();
    const fromTo = cut(pairValue[0], ':');
    if (!fromTo) throw malformed();
    const [rate, per] = cut(pairValue[1], '/') ?? [pairValue[1], '1'];
    const from = parseCurrency(trimSpace(fromTo[0]));
    const to = parseCurrency(trimSpace(fromTo[1]));
    try {
      rates.with(newRate(from, to, trimSpace(rate), trimSpace(per)));
    } catch (error) {
      if (error instanceof FxError) throw error.gateway();
      throw error;
    }
  }
  return rates;
}

/** The registered rate source (none by default: only currency "base" routes work then). */
export class Rates {
  constructor(readonly source: RateSource | null = null) {}

  /** Whether a source is registered. */
  isAvailable(): boolean {
    return this.source !== null;
  }

  /** The rate for a pair (the identity without a source when the currencies are equal). */
  async rate(ctx: Ctx, from: Currency, to: Currency, on: string): Promise<Rate | null> {
    if (from === to) return identityRate(from);
    if (this.source === null) return null;
    return this.source.rate(ctx, from, to, on);
  }
}

/** Rates from source. */
export function newRates(source: RateSource | null): Rates {
  return new Rates(source);
}

/** The FX settings: rounding, markup, quote lifetime. */
export interface Settings {
  /** The one rounding (EGYPAY_FX_ROUNDING, default half_up). */
  rounding: Rounding;
  /**
   * A spread in basis points added before the rounding (EGYPAY_FX_MARKUP_BPS, default 0). A
   * route rule's markup_bps replaces it for the candidates it routes.
   */
  markup_bps: number;
  /** How long a quote's rate is locked (EGYPAY_FX_QUOTE_TTL, default 1800). */
  quote_ttl_seconds: number;
}

/** half_up, no markup and a 30-minute quote lifetime. */
export function defaultSettings(): Settings {
  return { rounding: Rounding.HalfUp, markup_bps: 0, quote_ttl_seconds: 30 * 60 };
}

const pairKey = (from: Currency, to: Currency) => `${from}\u0000${to}`;

/** A table of rates by (from, to), as used by an evaluation. */
export class RateTable {
  readonly #rates = new Map<string, Rate>();

  /** A table of rates; a later rate for the same pair replaces an earlier one. */
  constructor(...rates: Rate[]) {
    for (const r of rates) this.insert(r);
  }

  /** Add a rate. */
  insert(rate: Rate): void {
    this.#rates.set(pairKey(rate.from, rate.to), rate);
  }

  /** The rate for a pair: direct, inverted, or the identity. */
  find(from: Currency, to: Currency): Rate | null {
    if (from === to) return identityRate(from);
    const direct = this.#rates.get(pairKey(from, to));
    if (direct) return { ...direct };
    const reverse = this.#rates.get(pairKey(to, from));
    if (reverse) return rateInverse(reverse);
    return null;
  }

  /** Whether there are no rates. */
  isEmpty(): boolean {
    return this.#rates.size === 0;
  }
}

/** A table of rates. */
export function newRateTable(...rates: Rate[]): RateTable {
  return new RateTable(...rates);
}
