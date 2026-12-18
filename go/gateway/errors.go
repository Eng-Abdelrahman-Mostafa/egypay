package gateway

import (
	"errors"
	"fmt"
	"slices"
)

// Operation names a gateway operation (for unsupported-operation errors and capabilities).
type Operation string

// The operations.
const (
	OpCheckout        Operation = "checkout"
	OpInquire         Operation = "inquire"
	OpRefund          Operation = "refund"
	OpVoid            Operation = "void"
	OpCapture         Operation = "capture"
	OpCancel          Operation = "cancel"
	OpWebhook         Operation = "webhook"
	OpReturn          Operation = "return"
	OpChargeSavedCard Operation = "charge_saved_card"
	OpPayout          Operation = "payout"
	OpComplete        Operation = "complete"
)

// Code is one of egypay's closed error codes (spec/behaviour/errors.md).
type Code string

// The error codes.
const (
	CodeUnknownDriver       Code = "unknown_driver"
	CodeNotConfigured       Code = "not_configured"
	CodeInvalidRequest      Code = "invalid_request"
	CodeUnsupported         Code = "unsupported"
	CodeProvider            Code = "provider"
	CodeHTTP                Code = "http"
	CodeCircuitOpen         Code = "circuit_open"
	CodeUnavailable         Code = "unavailable"
	CodeDecode              Code = "decode"
	CodeMissingSignature    Code = "missing_signature"
	CodeInvalidSignature    Code = "invalid_signature"
	CodeStaleCallback       Code = "stale_callback"
	CodeNotFound            Code = "not_found"
	CodeIdempotencyConflict Code = "idempotency_conflict"
	CodeRefundExceedsPaid   Code = "refund_exceeds_paid"
	CodeInvalidState        Code = "invalid_state"
	CodeConfig              Code = "config"
	CodeFx                  Code = "fx"
	CodeNotAllowed          Code = "not_allowed"
	CodeNoGateway           Code = "no_gateway"
	CodeFramework           Code = "framework"
	CodeDatabase            Code = "database"
)

// Error is every error egypay surfaces. Code decides how it is handled; the other fields carry
// the details each code has. Messages never contain secrets.
type Error struct {
	Code Code
	// Driver is the driver or gateway concerned, when there is one.
	Driver string
	// Message is the human-readable detail.
	Message string
	// Missing is the credential or option that is missing (not_configured).
	Missing string
	// Operation is the unsupported operation (unsupported).
	Operation Operation
	// Status is the provider's HTTP status (provider), 0 when unknown.
	Status int
	// ProviderCode is the provider's own error code (provider), when it gave one.
	ProviderCode string
	// Timeout and Connected describe an http error: whether it timed out, and whether a
	// connection was established before it failed.
	Timeout, Connected bool
	// FxCode is the conversion failure (fx): no_rate, amount_too_small, ...
	FxCode string
	// Reference, Status text and the refused operation (invalid_state).
	Reference, State, Action string
	// Requested and Refundable amounts (refund_exceeds_paid).
	Requested, Refundable string
	// Retryable reports a transient database error (deadlock, serialization failure).
	Retryable bool
	// Err is the wrapped cause, when there is one.
	Err error
}

// Error formats the error.
func (e *Error) Error() string {
	switch e.Code {
	case CodeUnknownDriver:
		return fmt.Sprintf("payment driver `%s` is not registered", e.Driver)
	case CodeNotConfigured:
		return fmt.Sprintf("payment driver `%s` is not configured: `%s` is missing", e.Driver, e.Missing)
	case CodeInvalidRequest:
		return "invalid payment request: " + e.Message
	case CodeUnsupported:
		return fmt.Sprintf("payment driver `%s` does not support `%s`", e.Driver, e.Operation)
	case CodeProvider:
		code := ""
		if e.ProviderCode != "" {
			code = " (" + e.ProviderCode + ")"
		}
		return fmt.Sprintf("payment provider `%s` refused the request%s: %s", e.Driver, code, e.Message)
	case CodeHTTP:
		return fmt.Sprintf("payment provider `%s` could not be reached: %s", e.Driver, e.Message)
	case CodeCircuitOpen:
		return fmt.Sprintf("payment driver `%s` is temporarily unavailable (circuit open)", e.Driver)
	case CodeUnavailable:
		return fmt.Sprintf("payment driver `%s` is not available: %s", e.Driver, e.Message)
	case CodeDecode:
		return fmt.Sprintf("unexpected response from `%s`: %s", e.Driver, e.Message)
	case CodeMissingSignature:
		return fmt.Sprintf("the `%s` callback is not signed", e.Driver)
	case CodeInvalidSignature:
		return fmt.Sprintf("the `%s` callback signature is invalid", e.Driver)
	case CodeStaleCallback:
		return fmt.Sprintf("the `%s` callback is too old or from the future", e.Driver)
	case CodeNotFound:
		return fmt.Sprintf("payment `%s` was not found", e.Reference)
	case CodeIdempotencyConflict:
		return fmt.Sprintf("idempotency key `%s` was already used for a different request", e.Message)
	case CodeRefundExceedsPaid:
		return fmt.Sprintf("cannot refund %s: only %s is refundable", e.Requested, e.Refundable)
	case CodeInvalidState:
		return fmt.Sprintf("payment `%s` is %s and cannot be %s", e.Reference, e.State, e.Action)
	case CodeConfig:
		return "egypay is misconfigured: " + e.Message
	case CodeFx:
		return "currency conversion failed: " + e.FxCode
	case CodeNotAllowed:
		reason := ""
		if e.Message != "" {
			reason = " (" + e.Message + ")"
		}
		return fmt.Sprintf("`%s` is not allowed for this payment by the routing rules%s", e.Driver, reason)
	case CodeNoGateway:
		return "no gateway can take this payment under the routing rules"
	default:
		return e.Message
	}
}

// Unwrap returns the cause.
func (e *Error) Unwrap() error { return e.Err }

// CodeString is the code as reported in vectors: `fx:<code>` for conversion failures.
func (e *Error) CodeString() string {
	if e.Code == CodeFx {
		return "fx:" + e.FxCode
	}
	return string(e.Code)
}

var inDoubt4xx = []int{408, 409, 425, 429}

// IsAmbiguous reports whether the provider may have acted: the attempt stays open and is
// inquired, never retried elsewhere.
func (e *Error) IsAmbiguous() bool {
	switch e.Code {
	case CodeHTTP:
		return e.Connected || e.Timeout
	case CodeDecode:
		return true
	case CodeProvider:
		return e.Status != 0 && (e.Status >= 500 || slices.Contains(inDoubt4xx, e.Status))
	}
	return false
}

// AllowsFailover reports whether the attempt certainly did not reach the provider or was
// certainly refused, so the next gateway may be tried.
func (e *Error) AllowsFailover() bool {
	switch e.Code {
	case CodeUnknownDriver, CodeNotConfigured, CodeUnsupported, CodeInvalidRequest,
		CodeCircuitOpen, CodeFx, CodeUnavailable:
		return true
	case CodeHTTP:
		return !e.Connected && !e.Timeout
	case CodeProvider:
		return e.Status >= 400 && e.Status < 500 && !slices.Contains(inDoubt4xx, e.Status)
	}
	return false
}

// IsOutage reports whether the error counts toward the circuit breaker.
func (e *Error) IsOutage() bool {
	switch e.Code {
	case CodeHTTP:
		return true
	case CodeProvider:
		return e.Status >= 500
	}
	return false
}

// IsSignatureFailure reports a missing, invalid or stale callback signature.
func (e *Error) IsSignatureFailure() bool {
	return e.Code == CodeMissingSignature || e.Code == CodeInvalidSignature || e.Code == CodeStaleCallback
}

// WebhookStatus is the HTTP status a webhook delivery that failed with this error is answered with.
func (e *Error) WebhookStatus() int {
	switch e.Code {
	case CodeUnknownDriver, CodeNotFound:
		return 404
	case CodeMissingSignature, CodeInvalidSignature, CodeStaleCallback, CodeNotConfigured:
		return 401
	case CodeInvalidRequest, CodeDecode, CodeUnsupported, CodeUnavailable:
		return 400
	case CodeCircuitOpen, CodeHTTP:
		return 503
	case CodeFx, CodeNoGateway:
		return 422
	case CodeNotAllowed:
		return 403
	case CodeIdempotencyConflict, CodeInvalidState:
		return 409
	}
	return 500
}

// StatusCode lets Laravel Go render the error with its webhook status.
func (e *Error) StatusCode() int { return e.WebhookStatus() }

// AsError returns err as an *Error: itself when it is one (or wraps one), otherwise a
// framework error carrying it.
func AsError(err error) *Error {
	if err == nil {
		return nil
	}
	var own *Error
	if errors.As(err, &own) {
		return own
	}
	return &Error{Code: CodeFramework, Message: err.Error(), Err: err}
}

// CodeOf is the code of err (framework for foreign errors), or "" for nil.
func CodeOf(err error) Code {
	if err == nil {
		return ""
	}
	return AsError(err).Code
}

// Constructors.

// ErrUnknownDriver is unknown_driver.
func ErrUnknownDriver(driver string) *Error { return &Error{Code: CodeUnknownDriver, Driver: driver} }

// ErrNotConfigured is not_configured.
func ErrNotConfigured(driver, missing string) *Error {
	return &Error{Code: CodeNotConfigured, Driver: driver, Missing: missing}
}

// ErrInvalidRequest is invalid_request.
func ErrInvalidRequest(format string, args ...any) *Error {
	return &Error{Code: CodeInvalidRequest, Message: fmt.Sprintf(format, args...)}
}

// ErrUnsupported is unsupported.
func ErrUnsupported(driver string, operation Operation) *Error {
	return &Error{Code: CodeUnsupported, Driver: driver, Operation: operation}
}

// ErrProvider is provider: the provider answered status and refused.
func ErrProvider(driver string, status int, code, message string) *Error {
	return &Error{Code: CodeProvider, Driver: driver, Status: status, ProviderCode: code, Message: message}
}

// ErrHTTP is http.
func ErrHTTP(driver, message string, timeout, connected bool) *Error {
	return &Error{Code: CodeHTTP, Driver: driver, Message: message, Timeout: timeout, Connected: connected}
}

// ErrConnectionRefused is an http error before any connection (the attempt may fail over).
func ErrConnectionRefused(driver string) *Error {
	return ErrHTTP(driver, "connection refused", false, false)
}

// ErrTimedOut is an http error after connecting (ambiguous).
func ErrTimedOut(driver string) *Error { return ErrHTTP(driver, "operation timed out", true, true) }

// ErrCircuitOpen is circuit_open.
func ErrCircuitOpen(driver string) *Error { return &Error{Code: CodeCircuitOpen, Driver: driver} }

// ErrUnavailable is unavailable.
func ErrUnavailable(driver, reason string) *Error {
	return &Error{Code: CodeUnavailable, Driver: driver, Message: reason}
}

// ErrDecode is decode.
func ErrDecode(driver, message string) *Error {
	return &Error{Code: CodeDecode, Driver: driver, Message: message}
}

// ErrMissingSignature is missing_signature.
func ErrMissingSignature(driver string) *Error {
	return &Error{Code: CodeMissingSignature, Driver: driver}
}

// ErrInvalidSignature is invalid_signature.
func ErrInvalidSignature(driver string) *Error {
	return &Error{Code: CodeInvalidSignature, Driver: driver}
}

// ErrStaleCallback is stale_callback.
func ErrStaleCallback(driver string) *Error { return &Error{Code: CodeStaleCallback, Driver: driver} }

// ErrNotFound is not_found.
func ErrNotFound(reference string) *Error { return &Error{Code: CodeNotFound, Reference: reference} }

// ErrIdempotencyConflict is idempotency_conflict.
func ErrIdempotencyConflict(key string) *Error {
	return &Error{Code: CodeIdempotencyConflict, Message: key}
}

// ErrRefundExceedsPaid is refund_exceeds_paid.
func ErrRefundExceedsPaid(requested, refundable string) *Error {
	return &Error{Code: CodeRefundExceedsPaid, Requested: requested, Refundable: refundable}
}

// ErrInvalidState is invalid_state.
func ErrInvalidState(reference, status, operation string) *Error {
	return &Error{Code: CodeInvalidState, Reference: reference, State: status, Action: operation}
}

// ErrConfig is config.
func ErrConfig(format string, args ...any) *Error {
	return &Error{Code: CodeConfig, Message: fmt.Sprintf(format, args...)}
}

// ErrFx is fx:<code>.
func ErrFx(code string) *Error { return &Error{Code: CodeFx, FxCode: code} }

// ErrNotAllowed is not_allowed.
func ErrNotAllowed(gateway, reason string) *Error {
	return &Error{Code: CodeNotAllowed, Driver: gateway, Message: reason}
}

// ErrNoGateway is no_gateway.
func ErrNoGateway() *Error { return &Error{Code: CodeNoGateway} }

// ErrFramework is framework.
func ErrFramework(format string, args ...any) *Error {
	return &Error{Code: CodeFramework, Message: fmt.Sprintf(format, args...)}
}

// ErrDatabase is database.
func ErrDatabase(err error, retryable bool) *Error {
	return &Error{Code: CodeDatabase, Message: err.Error(), Retryable: retryable, Err: err}
}
