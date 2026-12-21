/** The pure core operations: money, statuses, errors, scopes, secrets, config words, primitives. */
import {
  EgypayError,
  Scope,
  canTransition,
  currencyExponent,
  currencyNumeric,
  envName,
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
  isOpen,
  isPaid,
  isSensitiveKey,
  isUnsuccessful,
  moneyDecimal,
  moneyFromDecimal,
  parseAmountPolicy,
  parseCurrency,
  parseMode,
  parseStatus,
  parseStorage,
  redactText,
  redactedValue,
  signature,
  type JsonObject,
} from '../../../src/index.js';
import { bytes, errorJson, money, moneyJson, obj, registerHandlers, str } from '../vectors.js';

function testError(v: JsonObject): EgypayError {
  const driver = typeof v.driver === 'string' ? v.driver : 'x';
  const flag = (k: string) => v[k] === true;
  switch (str(v, 'code')) {
    case 'unknown_driver':
      return errUnknownDriver(driver);
    case 'not_configured':
      return errNotConfigured(driver, 'key');
    case 'invalid_request':
      return errInvalidRequest('bad');
    case 'unsupported':
      return errUnsupported(driver, 'refund');
    case 'provider':
      return errProvider(driver, typeof v.status === 'string' ? Number(v.status) : 0, '', 'refused');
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
  throw new Error('unknown error code ' + str(v, 'code'));
}

const attempt = <T>(f: () => T): { ok: T } | { err: unknown } => {
  try {
    return { ok: f() };
  } catch (err) {
    return { err };
  }
};

registerHandlers({
  'money.currency': (_ctx, c) => {
    const r = attempt(() => parseCurrency(str(c.input, 'code')));
    if ('err' in r) return errorJson(r.err);
    const n = currencyNumeric(r.ok);
    return {
      code: r.ok,
      exponent: String(currencyExponent(r.ok)),
      numeric: n === undefined ? null : String(n).padStart(3, '0'),
    };
  },
  'money.from_decimal': (_ctx, c) => {
    const currency = parseCurrency(str(c.input, 'currency'));
    const r = attempt(() => moneyFromDecimal(str(c.input, 'amount'), currency));
    return 'err' in r ? errorJson(r.err) : { result: moneyJson(r.ok) };
  },
  'money.to_decimal': (_ctx, c) => ({ decimal: moneyDecimal(money(c.input.money)) }),
  'status.transition': (_ctx, c) => ({
    allowed: canTransition(parseStatus(str(c.input, 'from')), parseStatus(str(c.input, 'to'))),
  }),
  'status.flags': (_ctx, c) => {
    const s = parseStatus(str(c.input, 'status'));
    return { is_paid: isPaid(s), is_open: isOpen(s), is_unsuccessful: isUnsuccessful(s) };
  },
  'error.classify': (_ctx, c) => {
    const e = testError(obj(c.input, 'error'));
    return {
      allows_failover: e.allowsFailover(),
      is_ambiguous: e.isAmbiguous(),
      is_outage: e.isOutage(),
      is_signature_failure: e.isSignatureFailure(),
      webhook_status: String(e.webhookStatus()),
    };
  },
  'scope.parse': (_ctx, c) => {
    const r = attempt(() => Scope.parse(str(c.input, 'value')));
    if ('err' in r) return errorJson(r.err);
    const s = r.ok;
    const owner = s.tenantId() ?? (s.isCentral() ? '' : null);
    return { scope: s.toString(), owner_key: owner };
  },
  'secret.redact': (_ctx, c) => {
    const secrets = (c.input.secrets as string[]).map(String);
    const text = typeof c.input.text === 'string' ? redactText(c.input.text, secrets) : null;
    return { value: redactedValue(c.input.value, secrets), text };
  },
  'secret.is_sensitive_key': (_ctx, c) => ({ sensitive: isSensitiveKey(str(c.input, 'key')) }),
  'config.env_name': (_ctx, c) => ({ env: envName(str(c.input, 'name')) }),
  'config.parse': (_ctx, c) => {
    const value = str(c.input, 'value');
    let parsed: string | null = null;
    switch (str(c.input, 'kind')) {
      case 'mode':
        try {
          parsed = parseMode(value);
        } catch {
          parsed = null;
        }
        break;
      case 'amount_policy':
        parsed = parseAmountPolicy(value) ?? null;
        break;
      case 'storage':
        parsed = parseStorage(value) ?? null;
        break;
      default:
        throw new Error('unknown kind');
    }
    return { parsed };
  },
  'signature.primitives': (_ctx, c) => {
    const i = c.input;
    const key = () => bytes(i.key);
    const msg = () => bytes(i.message);
    switch (str(i, 'function')) {
      case 'hmac_sha256_hex':
        return { output: signature.hmacSha256Hex(key(), msg()) };
      case 'hmac_sha256_base64':
        return { output: signature.hmacSha256Base64(key(), msg()) };
      case 'hmac_sha512_hex':
        return { output: signature.hmacSha512Hex(key(), msg()) };
      case 'hmac_sha3_512_hex':
        return { output: signature.hmacSha3512Hex(key(), msg()) };
      case 'sha256_hex':
        return { output: signature.sha256Hex(msg()) };
      case 'hex_eq':
        return { equal: signature.hexEq(str(i, 'left'), str(i, 'right')) };
      case 'exact_eq':
        return { equal: signature.exactEq(str(i, 'left'), str(i, 'right')) };
      case 'constant_time_eq':
        return { equal: signature.constantTimeEq(bytes(i.left), bytes(i.right)) };
      case 'rfc3986':
        return { output: signature.rfc3986(str(i, 'text')) };
      case 'php_urlencode':
        return { output: signature.phpUrlEncode(str(i, 'text')) };
    }
    throw new Error('unknown primitive ' + str(i, 'function'));
  },
});
