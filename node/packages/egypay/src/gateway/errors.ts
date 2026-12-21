/** The operations a driver may or may not support. */
export const Operation = {
  Checkout: 'checkout',
  Inquire: 'inquire',
  Refund: 'refund',
  Void: 'void',
  Capture: 'capture',
  Cancel: 'cancel',
  Webhook: 'webhook',
  Return: 'return',
  ChargeSavedCard: 'charge_saved_card',
  Payout: 'payout',
  Complete: 'complete',
} as const;
export type Operation = (typeof Operation)[keyof typeof Operation];

/** The closed error codes (spec/behaviour/errors.md). */
export const Code = {
  UnknownDriver: 'unknown_driver',
  NotConfigured: 'not_configured',
  InvalidRequest: 'invalid_request',
  Unsupported: 'unsupported',
  Provider: 'provider',
  Http: 'http',
  CircuitOpen: 'circuit_open',
  Unavailable: 'unavailable',
  Decode: 'decode',
  MissingSignature: 'missing_signature',
  InvalidSignature: 'invalid_signature',
  StaleCallback: 'stale_callback',
  NotFound: 'not_found',
  IdempotencyConflict: 'idempotency_conflict',
  RefundExceedsPaid: 'refund_exceeds_paid',
  InvalidState: 'invalid_state',
  Config: 'config',
  Fx: 'fx',
  NotAllowed: 'not_allowed',
  NoGateway: 'no_gateway',
  Framework: 'framework',
  Database: 'database',
} as const;
export type Code = (typeof Code)[keyof typeof Code];

const inDoubt4xx = [408, 409, 425, 429];

export interface EgypayErrorFields {
  code: Code;
  driver?: string;
  message?: string;
  missing?: string;
  operation?: Operation | string;
  status?: number;
  providerCode?: string;
  timeout?: boolean;
  connected?: boolean;
  fxCode?: string;
  reference?: string;
  state?: string;
  action?: string;
  requested?: string;
  refundable?: string;
  retryable?: boolean;
  cause?: unknown;
}

/** Every error egypay surfaces: one closed code plus the details that code carries. */
export class EgypayError extends Error {
  readonly code: Code;
  readonly driver: string;
  readonly detail: string;
  readonly missing: string;
  readonly operation: string;
  /** The provider's HTTP status (0 when unknown). */
  readonly status: number;
  readonly providerCode: string;
  readonly timeout: boolean;
  readonly connected: boolean;
  readonly fxCode: string;
  readonly reference: string;
  readonly state: string;
  readonly action: string;
  readonly requested: string;
  readonly refundable: string;
  readonly retryable: boolean;

  constructor(fields: EgypayErrorFields) {
    super('', fields.cause === undefined ? undefined : { cause: fields.cause });
    this.name = 'EgypayError';
    this.code = fields.code;
    this.driver = fields.driver ?? '';
    this.detail = fields.message ?? '';
    this.missing = fields.missing ?? '';
    this.operation = fields.operation ?? '';
    this.status = fields.status ?? 0;
    this.providerCode = fields.providerCode ?? '';
    this.timeout = fields.timeout ?? false;
    this.connected = fields.connected ?? false;
    this.fxCode = fields.fxCode ?? '';
    this.reference = fields.reference ?? '';
    this.state = fields.state ?? '';
    this.action = fields.action ?? '';
    this.requested = fields.requested ?? '';
    this.refundable = fields.refundable ?? '';
    this.retryable = fields.retryable ?? false;
    this.message = this.describe();
  }

  private describe(): string {
    switch (this.code) {
      case Code.UnknownDriver:
        return `payment driver \`${this.driver}\` is not registered`;
      case Code.NotConfigured:
        return `payment driver \`${this.driver}\` is not configured: \`${this.missing}\` is missing`;
      case Code.InvalidRequest:
        return 'invalid payment request: ' + this.detail;
      case Code.Unsupported:
        return `payment driver \`${this.driver}\` does not support \`${this.operation}\``;
      case Code.Provider:
        return `payment provider \`${this.driver}\` refused the request${this.providerCode ? ` (${this.providerCode})` : ''}: ${this.detail}`;
      case Code.Http:
        return `payment provider \`${this.driver}\` could not be reached: ${this.detail}`;
      case Code.CircuitOpen:
        return `payment driver \`${this.driver}\` is temporarily unavailable (circuit open)`;
      case Code.Unavailable:
        return `payment driver \`${this.driver}\` is not available: ${this.detail}`;
      case Code.Decode:
        return `unexpected response from \`${this.driver}\`: ${this.detail}`;
      case Code.MissingSignature:
        return `the \`${this.driver}\` callback is not signed`;
      case Code.InvalidSignature:
        return `the \`${this.driver}\` callback signature is invalid`;
      case Code.StaleCallback:
        return `the \`${this.driver}\` callback is too old or from the future`;
      case Code.NotFound:
        return `payment \`${this.reference}\` was not found`;
      case Code.IdempotencyConflict:
        return `idempotency key \`${this.detail}\` was already used for a different request`;
      case Code.RefundExceedsPaid:
        return `cannot refund ${this.requested}: only ${this.refundable} is refundable`;
      case Code.InvalidState:
        return `payment \`${this.reference}\` is ${this.state} and cannot be ${this.action}`;
      case Code.Config:
        return 'egypay is misconfigured: ' + this.detail;
      case Code.Fx:
        return 'currency conversion failed: ' + this.fxCode;
      case Code.NotAllowed:
        return `\`${this.driver}\` is not allowed for this payment by the routing rules${this.detail ? ` (${this.detail})` : ''}`;
      case Code.NoGateway:
        return 'no gateway can take this payment under the routing rules';
      default:
        return this.detail;
    }
  }

  /** The code as written in vectors and stored rows (`fx:<code>` for conversions). */
  codeString(): string {
    return this.code === Code.Fx ? 'fx:' + this.fxCode : this.code;
  }

  /** The provider may have acted: the attempt stays open and is inquired, never retried elsewhere. */
  isAmbiguous(): boolean {
    switch (this.code) {
      case Code.Http:
        return this.connected || this.timeout;
      case Code.Decode:
        return true;
      case Code.Provider:
        return this.status !== 0 && (this.status >= 500 || inDoubt4xx.includes(this.status));
    }
    return false;
  }

  /** The attempt certainly did nothing at the provider: the next gateway may be tried. */
  allowsFailover(): boolean {
    switch (this.code) {
      case Code.UnknownDriver:
      case Code.NotConfigured:
      case Code.Unsupported:
      case Code.InvalidRequest:
      case Code.CircuitOpen:
      case Code.Fx:
      case Code.Unavailable:
        return true;
      case Code.Http:
        return !this.connected && !this.timeout;
      case Code.Provider:
        return this.status >= 400 && this.status < 500 && !inDoubt4xx.includes(this.status);
    }
    return false;
  }

  /** Counts toward the circuit breaker. */
  isOutage(): boolean {
    switch (this.code) {
      case Code.Http:
        return true;
      case Code.Provider:
        return this.status >= 500;
    }
    return false;
  }

  isSignatureFailure(): boolean {
    return this.code === Code.MissingSignature || this.code === Code.InvalidSignature || this.code === Code.StaleCallback;
  }

  /** The HTTP status a webhook delivery that failed with this error is answered with. */
  webhookStatus(): number {
    switch (this.code) {
      case Code.UnknownDriver:
      case Code.NotFound:
        return 404;
      case Code.MissingSignature:
      case Code.InvalidSignature:
      case Code.StaleCallback:
      case Code.NotConfigured:
        return 401;
      case Code.InvalidRequest:
      case Code.Decode:
      case Code.Unsupported:
      case Code.Unavailable:
        return 400;
      case Code.CircuitOpen:
      case Code.Http:
        return 503;
      case Code.Fx:
      case Code.NoGateway:
        return 422;
      case Code.NotAllowed:
        return 403;
      case Code.IdempotencyConflict:
      case Code.InvalidState:
        return 409;
    }
    return 500;
  }

  /** Same as {@link webhookStatus}: the HTTP status for this error. */
  statusCode(): number {
    return this.webhookStatus();
  }
}

/** Any thrown value as an {@link EgypayError} (foreign errors become `framework`). */
export function asError(error: unknown): EgypayError {
  if (error instanceof EgypayError) return error;
  const message = error instanceof Error ? error.message : String(error);
  return new EgypayError({ code: Code.Framework, message, cause: error });
}

/** The code of any thrown value. */
export function codeOf(error: unknown): Code | '' {
  if (error === null || error === undefined) return '';
  return asError(error).code;
}

/** Whether a value is an egypay error with this code. */
export function isCode(error: unknown, code: Code): boolean {
  return error instanceof EgypayError && error.code === code;
}

export const errUnknownDriver = (driver: string) => new EgypayError({ code: Code.UnknownDriver, driver });
export const errNotConfigured = (driver: string, missing: string) =>
  new EgypayError({ code: Code.NotConfigured, driver, missing });
export const errInvalidRequest = (message: string) => new EgypayError({ code: Code.InvalidRequest, message });
export const errUnsupported = (driver: string, operation: Operation | string) =>
  new EgypayError({ code: Code.Unsupported, driver, operation });
export const errProvider = (driver: string, status: number, providerCode: string, message: string) =>
  new EgypayError({ code: Code.Provider, driver, status, providerCode, message });
export const errHttp = (driver: string, message: string, timeout: boolean, connected: boolean) =>
  new EgypayError({ code: Code.Http, driver, message, timeout, connected });
export const errConnectionRefused = (driver: string) => errHttp(driver, 'connection refused', false, false);
export const errTimedOut = (driver: string) => errHttp(driver, 'operation timed out', true, true);
export const errCircuitOpen = (driver: string) => new EgypayError({ code: Code.CircuitOpen, driver });
export const errUnavailable = (driver: string, reason: string) =>
  new EgypayError({ code: Code.Unavailable, driver, message: reason });
export const errDecode = (driver: string, message: string) => new EgypayError({ code: Code.Decode, driver, message });
export const errMissingSignature = (driver: string) => new EgypayError({ code: Code.MissingSignature, driver });
export const errInvalidSignature = (driver: string) => new EgypayError({ code: Code.InvalidSignature, driver });
export const errStaleCallback = (driver: string) => new EgypayError({ code: Code.StaleCallback, driver });
export const errNotFound = (reference: string) => new EgypayError({ code: Code.NotFound, reference });
export const errIdempotencyConflict = (key: string) =>
  new EgypayError({ code: Code.IdempotencyConflict, message: key });
export const errRefundExceedsPaid = (requested: string, refundable: string) =>
  new EgypayError({ code: Code.RefundExceedsPaid, requested, refundable });
export const errInvalidState = (reference: string, status: string, action: string) =>
  new EgypayError({ code: Code.InvalidState, reference, state: status, action });
export const errConfig = (message: string) => new EgypayError({ code: Code.Config, message });
export const errFx = (fxCode: string) => new EgypayError({ code: Code.Fx, fxCode });
export const errNotAllowed = (gateway: string, reason: string) =>
  new EgypayError({ code: Code.NotAllowed, driver: gateway, message: reason });
export const errNoGateway = () => new EgypayError({ code: Code.NoGateway });
export const errFramework = (message: string, cause?: unknown) =>
  new EgypayError({ code: Code.Framework, message, cause });
export const errDatabase = (cause: unknown, retryable: boolean) =>
  new EgypayError({
    code: Code.Database,
    message: cause instanceof Error ? cause.message : String(cause),
    retryable,
    cause,
  });
