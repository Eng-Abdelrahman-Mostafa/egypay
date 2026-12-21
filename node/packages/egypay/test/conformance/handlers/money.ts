/** The money operations: currency conversion, fees and the circuit breaker. */
import { Breaker } from '../../../src/circuit/index.js';
import { Rule, Schedule } from '../../../src/fees/index.js';
import { FxError, convert, parseRounding, rateFromJson, refundShare } from '../../../src/fx/index.js';
import {
  EgypayError,
  errCircuitOpen,
  errConfig,
  errDecode,
  errFramework,
  errFx,
  errHttp,
  errIdempotencyConflict,
  errInvalidRequest,
  errInvalidSignature,
  errInvalidState,
  errMissingSignature,
  errNoGateway,
  errNotAllowed,
  errNotConfigured,
  errNotFound,
  errProvider,
  errRefundExceedsPaid,
  errStaleCallback,
  errUnavailable,
  errUnknownDriver,
  errUnsupported,
  isObject,
  withTime,
  type Ctx,
  type Json,
  type JsonObject,
  type Money,
} from '../../../src/index.js';
import { int, money, moneyJson, registerHandlers, str, toVector, type Case } from '../vectors.js';

function fxResult(f: () => Money): Json {
  try {
    return moneyJson(f());
  } catch (error) {
    if (error instanceof FxError) return { error: error.code };
    return null;
  }
}

/** A decimal string as an unsigned integer below 2^bits. */
function uint(text: string, bits: number): bigint {
  if (!/^\d+$/.test(text)) throw new Error(`\`${text}\` is not an unsigned integer`);
  const n = BigInt(text);
  if (n >= 2n ** BigInt(bits)) throw new Error(`\`${text}\` is out of range`);
  return n;
}

function fxConvert(_ctx: Ctx, c: Case): Json {
  const input = c.input;
  const rate = rateFromJson(input.rate);
  const rounding = parseRounding(str(input, 'rounding'));
  const markup = Number(uint(str(input, 'markup_bps'), 32));
  const step = int(input, 'step');
  return fxResult(() => convert(money(input.base), rate, rounding, markup, step));
}

function fxRefundShare(_ctx: Ctx, c: Case): Json {
  const m = (key: string) => money(c.input[key]);
  return fxResult(() =>
    refundShare(m('base_total'), m('presentment_total'), m('base_refund'), m('base_refunded_before'), m('presentment_refunded_before')),
  );
}

/** A rule whose numbers are decimal strings. */
function feeRule(value: unknown): Rule {
  const v: JsonObject = isObject(value) ? value : {};
  const optInt = (key: string) => (typeof v[key] === 'string' ? int(v, key) : null);
  const optStr = (key: string) => (typeof v[key] === 'string' ? (v[key] as string) : null);
  return new Rule({
    bps: typeof v.bps === 'string' ? Number(uint(v.bps, 32)) : 0,
    fixed_minor: typeof v.fixed_minor === 'string' ? int(v, 'fixed_minor') : 0n,
    min_minor: optInt('min_minor'),
    max_minor: optInt('max_minor'),
    provider: optStr('provider'),
    currency: optStr('currency'),
    method: optStr('method'),
    name: optStr('name'),
  });
}

const feeRules = (value: unknown): Rule[] => (Array.isArray(value) ? value.map(feeRule) : []);

function feesFee(_ctx: Ctx, c: Case): Json {
  return { fee: moneyJson(feeRule(c.input.rule).fee(money(c.input.amount))) };
}

function feesQuote(_ctx: Ctx, c: Case): Json {
  const input = c.input;
  const schedule = new Schedule();
  const raw: JsonObject = isObject(input.schedule) ? input.schedule : {};
  for (const rule of feeRules(raw.gateway)) schedule.gateway(rule);
  for (const rule of feeRules(raw.commission)) schedule.commission(rule);
  for (const rule of feeRules(raw.surcharge)) schedule.surcharge(rule);
  const amount = money(input.amount);
  const method = typeof input.method === 'string' ? input.method : '';
  const provider = str(input, 'provider');
  const quote = schedule.quote(provider, amount, method, input.paid_from_balance === true);
  return { quote: toVector(quote), surcharge: moneyJson(schedule.surchargeFor(provider, amount, method)) };
}

/** An error of a code from the closed vocabulary (errors.md). */
function testError(v: JsonObject): EgypayError {
  const driver = typeof v.driver === 'string' ? v.driver : 'x';
  const flag = (k: string) => v[k] === true;
  const code = str(v, 'code');
  switch (code) {
    case 'unknown_driver':
      return errUnknownDriver(driver);
    case 'not_configured':
      return errNotConfigured(driver, 'key');
    case 'invalid_request':
      return errInvalidRequest('bad');
    case 'unsupported':
      return errUnsupported(driver, 'refund');
    case 'provider': {
      let status = 0;
      if (typeof v.status === 'string') {
        if (!/^[+-]?\d+$/.test(v.status)) throw new Error(`bad status ${v.status}`);
        status = Number(v.status);
      }
      return errProvider(driver, status, '', 'refused');
    }
    case 'http':
      return errHttp(driver, 'unreachable', flag('timeout'), flag('connected'));
    case 'circuit_open':
      return errCircuitOpen(driver);
    case 'unavailable':
      return errUnavailable(driver, 'off');
    case 'decode':
      return errDecode(driver, 'not JSON');
    case 'missing_signature':
      return errMissingSignature(driver);
    case 'invalid_signature':
      return errInvalidSignature(driver);
    case 'stale_callback':
      return errStaleCallback(driver);
    case 'not_found':
      return errNotFound('pay_x');
    case 'idempotency_conflict':
      return errIdempotencyConflict('key');
    case 'refund_exceeds_paid':
      return errRefundExceedsPaid('2', '1');
    case 'invalid_state':
      return errInvalidState('pay_x', 'paid', 'voided');
    case 'config':
      return errConfig('bad');
    case 'fx':
      return errFx('no_rate');
    case 'not_allowed':
      return errNotAllowed(driver, '');
    case 'no_gateway':
      return errNoGateway();
    case 'framework':
      return errFramework('boom');
    case 'database':
      return new EgypayError({ code: 'database', message: 'boom', retryable: flag('retryable') });
  }
  throw new Error('unknown error code ' + code);
}

/**
 * Drive a breaker step by step. cooldown is zero (the half-open state comes at once) or long (it
 * never comes during the case); the clock is frozen.
 */
async function circuitSequence(ctx: Ctx, c: Case): Promise<Json> {
  const input = c.input;
  let cooldownMs: number;
  switch (str(input, 'cooldown')) {
    case 'zero':
      cooldownMs = 0;
      break;
    case 'long':
      cooldownMs = 3_600_000;
      break;
    default:
      throw new Error(`unknown cooldown ${str(input, 'cooldown')}`);
  }
  const threshold = Number(uint(str(input, 'threshold'), 32));
  const frozen = withTime(ctx, new Date(Date.UTC(2026, 11, 18, 12, 0, 0)));
  const breaker = new Breaker(threshold, cooldownMs);
  const closed: boolean[] = [];
  for (const raw of Array.isArray(input.steps) ? input.steps : []) {
    const step: JsonObject = isObject(raw) ? raw : {};
    const owner = typeof step.owner === 'string' ? step.owner : '';
    const name = str(step, 'gateway');
    const action = str(step, 'do');
    switch (action) {
      case 'record':
        await breaker.record(frozen, owner, name, isObject(step.error) ? testError(step.error) : null);
        break;
      case 'check':
        closed.push(await breaker.isClosed(frozen, owner, name));
        break;
      default:
        throw new Error(`unknown step ${action}`);
    }
  }
  return { closed };
}

registerHandlers({
  'fx.convert': fxConvert,
  'fx.refund_share': fxRefundShare,
  'fees.fee': feesFee,
  'fees.quote': feesQuote,
  'circuit.sequence': circuitSequence,
});
