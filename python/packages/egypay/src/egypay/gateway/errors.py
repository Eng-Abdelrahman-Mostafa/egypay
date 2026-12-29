"""The closed error vocabulary (spec/behaviour/errors.md): one exception type, one code per failure."""

from __future__ import annotations

from enum import StrEnum


class Operation(StrEnum):
    """The operations a driver may or may not support."""

    CHECKOUT = "checkout"
    INQUIRE = "inquire"
    REFUND = "refund"
    VOID = "void"
    CAPTURE = "capture"
    CANCEL = "cancel"
    WEBHOOK = "webhook"
    RETURN = "return"
    CHARGE_SAVED_CARD = "charge_saved_card"
    PAYOUT = "payout"
    COMPLETE = "complete"


class Code(StrEnum):
    """The closed error codes (spec/behaviour/errors.md)."""

    UNKNOWN_DRIVER = "unknown_driver"
    NOT_CONFIGURED = "not_configured"
    INVALID_REQUEST = "invalid_request"
    UNSUPPORTED = "unsupported"
    PROVIDER = "provider"
    HTTP = "http"
    CIRCUIT_OPEN = "circuit_open"
    UNAVAILABLE = "unavailable"
    DECODE = "decode"
    MISSING_SIGNATURE = "missing_signature"
    INVALID_SIGNATURE = "invalid_signature"
    STALE_CALLBACK = "stale_callback"
    NOT_FOUND = "not_found"
    IDEMPOTENCY_CONFLICT = "idempotency_conflict"
    REFUND_EXCEEDS_PAID = "refund_exceeds_paid"
    INVALID_STATE = "invalid_state"
    CONFIG = "config"
    FX = "fx"
    NOT_ALLOWED = "not_allowed"
    NO_GATEWAY = "no_gateway"
    FRAMEWORK = "framework"
    DATABASE = "database"


_IN_DOUBT_4XX = (408, 409, 425, 429)


class EgypayError(Exception):
    """Every error egypay surfaces: one closed code plus the details that code carries.

    ``message`` (the constructor argument) is stored as ``detail``; ``message`` (the attribute)
    and ``str(error)`` are the full description.
    """

    code: Code
    driver: str
    detail: str
    missing: str
    operation: str
    status: int
    """The provider's HTTP status (0 when unknown)."""
    provider_code: str
    timeout: bool
    connected: bool
    fx_code: str
    reference: str
    state: str
    action: str
    requested: str
    refundable: str
    retryable: bool
    cause: object
    message: str

    def __init__(
        self,
        code: Code | str,
        *,
        driver: str = "",
        message: str = "",
        missing: str = "",
        operation: str = "",
        status: int = 0,
        provider_code: str = "",
        timeout: bool = False,
        connected: bool = False,
        fx_code: str = "",
        reference: str = "",
        state: str = "",
        action: str = "",
        requested: str = "",
        refundable: str = "",
        retryable: bool = False,
        cause: object = None,
    ) -> None:
        self.code = Code(code)
        self.driver = driver
        self.detail = message
        self.missing = missing
        self.operation = str(operation)
        self.status = status
        self.provider_code = provider_code
        self.timeout = timeout
        self.connected = connected
        self.fx_code = fx_code
        self.reference = reference
        self.state = state
        self.action = action
        self.requested = requested
        self.refundable = refundable
        self.retryable = retryable
        self.cause = cause
        if isinstance(cause, BaseException):
            self.__cause__ = cause
        self.message = self._describe()
        super().__init__(self.message)

    def _describe(self) -> str:
        match self.code:
            case Code.UNKNOWN_DRIVER:
                return f"payment driver `{self.driver}` is not registered"
            case Code.NOT_CONFIGURED:
                return f"payment driver `{self.driver}` is not configured: `{self.missing}` is missing"
            case Code.INVALID_REQUEST:
                return "invalid payment request: " + self.detail
            case Code.UNSUPPORTED:
                return f"payment driver `{self.driver}` does not support `{self.operation}`"
            case Code.PROVIDER:
                code = f" ({self.provider_code})" if self.provider_code else ""
                return f"payment provider `{self.driver}` refused the request{code}: {self.detail}"
            case Code.HTTP:
                return f"payment provider `{self.driver}` could not be reached: {self.detail}"
            case Code.CIRCUIT_OPEN:
                return f"payment driver `{self.driver}` is temporarily unavailable (circuit open)"
            case Code.UNAVAILABLE:
                return f"payment driver `{self.driver}` is not available: {self.detail}"
            case Code.DECODE:
                return f"unexpected response from `{self.driver}`: {self.detail}"
            case Code.MISSING_SIGNATURE:
                return f"the `{self.driver}` callback is not signed"
            case Code.INVALID_SIGNATURE:
                return f"the `{self.driver}` callback signature is invalid"
            case Code.STALE_CALLBACK:
                return f"the `{self.driver}` callback is too old or from the future"
            case Code.NOT_FOUND:
                return f"payment `{self.reference}` was not found"
            case Code.IDEMPOTENCY_CONFLICT:
                return f"idempotency key `{self.detail}` was already used for a different request"
            case Code.REFUND_EXCEEDS_PAID:
                return f"cannot refund {self.requested}: only {self.refundable} is refundable"
            case Code.INVALID_STATE:
                return f"payment `{self.reference}` is {self.state} and cannot be {self.action}"
            case Code.CONFIG:
                return "egypay is misconfigured: " + self.detail
            case Code.FX:
                return "currency conversion failed: " + self.fx_code
            case Code.NOT_ALLOWED:
                reason = f" ({self.detail})" if self.detail else ""
                return f"`{self.driver}` is not allowed for this payment by the routing rules{reason}"
            case Code.NO_GATEWAY:
                return "no gateway can take this payment under the routing rules"
        return self.detail

    def __repr__(self) -> str:
        return f"EgypayError({self.code.value!r}, {self.message!r})"

    def code_string(self) -> str:
        """The code as written in vectors and stored rows (`fx:<code>` for conversions)."""
        return "fx:" + self.fx_code if self.code == Code.FX else self.code.value

    def is_ambiguous(self) -> bool:
        """The provider may have acted: the attempt stays open and is inquired, never retried elsewhere."""
        match self.code:
            case Code.HTTP:
                return self.connected or self.timeout
            case Code.DECODE:
                return True
            case Code.PROVIDER:
                return self.status != 0 and (self.status >= 500 or self.status in _IN_DOUBT_4XX)
        return False

    def allows_failover(self) -> bool:
        """The attempt certainly did nothing at the provider: the next gateway may be tried."""
        match self.code:
            case (
                Code.UNKNOWN_DRIVER
                | Code.NOT_CONFIGURED
                | Code.UNSUPPORTED
                | Code.INVALID_REQUEST
                | Code.CIRCUIT_OPEN
                | Code.FX
                | Code.UNAVAILABLE
            ):
                return True
            case Code.HTTP:
                return not self.connected and not self.timeout
            case Code.PROVIDER:
                return 400 <= self.status < 500 and self.status not in _IN_DOUBT_4XX
        return False

    def is_outage(self) -> bool:
        """Counts toward the circuit breaker."""
        match self.code:
            case Code.HTTP:
                return True
            case Code.PROVIDER:
                return self.status >= 500
        return False

    def is_signature_failure(self) -> bool:
        return self.code in (Code.MISSING_SIGNATURE, Code.INVALID_SIGNATURE, Code.STALE_CALLBACK)

    def webhook_status(self) -> int:
        """The HTTP status a webhook delivery that failed with this error is answered with."""
        match self.code:
            case Code.UNKNOWN_DRIVER | Code.NOT_FOUND:
                return 404
            case Code.MISSING_SIGNATURE | Code.INVALID_SIGNATURE | Code.STALE_CALLBACK | Code.NOT_CONFIGURED:
                return 401
            case Code.INVALID_REQUEST | Code.DECODE | Code.UNSUPPORTED | Code.UNAVAILABLE:
                return 400
            case Code.CIRCUIT_OPEN | Code.HTTP:
                return 503
            case Code.FX | Code.NO_GATEWAY:
                return 422
            case Code.NOT_ALLOWED:
                return 403
            case Code.IDEMPOTENCY_CONFLICT | Code.INVALID_STATE:
                return 409
        return 500

    def status_code(self) -> int:
        """Same as :meth:`webhook_status`: the HTTP status for this error."""
        return self.webhook_status()


def as_error(error: object) -> EgypayError:
    """Any raised value as an :class:`EgypayError` (foreign errors become `framework`)."""
    if isinstance(error, EgypayError):
        return error
    return EgypayError(Code.FRAMEWORK, message=str(error), cause=error)


def code_of(error: object) -> Code | str:
    """The code of any raised value ('' for None)."""
    if error is None:
        return ""
    return as_error(error).code


def is_code(error: object, code: Code | str) -> bool:
    """Whether a value is an egypay error with this code."""
    return isinstance(error, EgypayError) and error.code == code


def err_unknown_driver(driver: str) -> EgypayError:
    return EgypayError(Code.UNKNOWN_DRIVER, driver=driver)


def err_not_configured(driver: str, missing: str) -> EgypayError:
    return EgypayError(Code.NOT_CONFIGURED, driver=driver, missing=missing)


def err_invalid_request(message: str) -> EgypayError:
    return EgypayError(Code.INVALID_REQUEST, message=message)


def err_unsupported(driver: str, operation: Operation | str) -> EgypayError:
    return EgypayError(Code.UNSUPPORTED, driver=driver, operation=str(operation))


def err_provider(driver: str, status: int, provider_code: str, message: str) -> EgypayError:
    return EgypayError(
        Code.PROVIDER, driver=driver, status=status, provider_code=provider_code, message=message
    )


def err_http(driver: str, message: str, timeout: bool, connected: bool) -> EgypayError:
    return EgypayError(Code.HTTP, driver=driver, message=message, timeout=timeout, connected=connected)


def err_connection_refused(driver: str) -> EgypayError:
    return err_http(driver, "connection refused", False, False)


def err_timed_out(driver: str) -> EgypayError:
    return err_http(driver, "operation timed out", True, True)


def err_circuit_open(driver: str) -> EgypayError:
    return EgypayError(Code.CIRCUIT_OPEN, driver=driver)


def err_unavailable(driver: str, reason: str) -> EgypayError:
    return EgypayError(Code.UNAVAILABLE, driver=driver, message=reason)


def err_decode(driver: str, message: str) -> EgypayError:
    return EgypayError(Code.DECODE, driver=driver, message=message)


def err_missing_signature(driver: str) -> EgypayError:
    return EgypayError(Code.MISSING_SIGNATURE, driver=driver)


def err_invalid_signature(driver: str) -> EgypayError:
    return EgypayError(Code.INVALID_SIGNATURE, driver=driver)


def err_stale_callback(driver: str) -> EgypayError:
    return EgypayError(Code.STALE_CALLBACK, driver=driver)


def err_not_found(reference: str) -> EgypayError:
    return EgypayError(Code.NOT_FOUND, reference=reference)


def err_idempotency_conflict(key: str) -> EgypayError:
    return EgypayError(Code.IDEMPOTENCY_CONFLICT, message=key)


def err_refund_exceeds_paid(requested: str, refundable: str) -> EgypayError:
    return EgypayError(Code.REFUND_EXCEEDS_PAID, requested=requested, refundable=refundable)


def err_invalid_state(reference: str, status: str, action: str) -> EgypayError:
    return EgypayError(Code.INVALID_STATE, reference=reference, state=status, action=action)


def err_config(message: str) -> EgypayError:
    return EgypayError(Code.CONFIG, message=message)


def err_fx(fx_code: str) -> EgypayError:
    return EgypayError(Code.FX, fx_code=fx_code)


def err_not_allowed(gateway: str, reason: str) -> EgypayError:
    return EgypayError(Code.NOT_ALLOWED, driver=gateway, message=reason)


def err_no_gateway() -> EgypayError:
    return EgypayError(Code.NO_GATEWAY)


def err_framework(message: str, cause: object = None) -> EgypayError:
    return EgypayError(Code.FRAMEWORK, message=message, cause=cause)


def err_database(cause: object, retryable: bool) -> EgypayError:
    return EgypayError(Code.DATABASE, message=str(cause), retryable=retryable, cause=cause)
