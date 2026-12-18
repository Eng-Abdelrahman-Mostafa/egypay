package vectors

import (
	"context"
	"fmt"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func simple(f func(input map[string]any) any) Handler {
	return func(_ context.Context, c *Case) (any, error) { return f(c.Input), nil }
}

// testError builds an error of each code (error.classify).
func testError(v map[string]any) *gateway.Error {
	driver := "x"
	if d, ok := v["driver"].(string); ok {
		driver = d
	}
	flag := func(k string) bool { b, _ := v[k].(bool); return b }
	switch Str(v, "code") {
	case "unknown_driver":
		return gateway.ErrUnknownDriver(driver)
	case "not_configured":
		return gateway.ErrNotConfigured(driver, "key")
	case "invalid_request":
		return gateway.ErrInvalidRequest("bad")
	case "unsupported":
		return gateway.ErrUnsupported(driver, gateway.OpRefund)
	case "provider":
		status := 0
		if s, ok := v["status"].(string); ok {
			fmt.Sscan(s, &status)
		}
		return gateway.ErrProvider(driver, status, "", "refused")
	case "http":
		return gateway.ErrHTTP(driver, "unreachable", flag("timeout"), flag("connected"))
	case "circuit_open":
		return gateway.ErrCircuitOpen(driver)
	case "unavailable":
		return gateway.ErrUnavailable(driver, "off")
	case "decode":
		return gateway.ErrDecode(driver, "not JSON")
	case "missing_signature":
		return gateway.ErrMissingSignature(driver)
	case "invalid_signature":
		return gateway.ErrInvalidSignature(driver)
	case "stale_callback":
		return gateway.ErrStaleCallback(driver)
	case "not_found":
		return gateway.ErrNotFound("pay_x")
	case "idempotency_conflict":
		return gateway.ErrIdempotencyConflict("key")
	case "refund_exceeds_paid":
		return gateway.ErrRefundExceedsPaid("2", "1")
	case "invalid_state":
		return gateway.ErrInvalidState("pay_x", "paid", "voided")
	case "config":
		return gateway.ErrConfig("bad")
	case "fx":
		return gateway.ErrFx("no_rate")
	case "not_allowed":
		return gateway.ErrNotAllowed(driver, "")
	case "no_gateway":
		return gateway.ErrNoGateway()
	case "framework":
		return gateway.ErrFramework("boom")
	case "database":
		return &gateway.Error{Code: gateway.CodeDatabase, Message: "boom", Retryable: flag("retryable")}
	}
	panic("unknown error code " + Str(v, "code"))
}

// CoreHandlers are the pure core operations: money, statuses, errors, scopes, secrets,
// configuration words and the signature primitives.
func CoreHandlers() Handlers {
	return Handlers{
		"money.currency": simple(func(in map[string]any) any {
			c, err := gateway.ParseCurrency(Str(in, "code"))
			if err != nil {
				return ErrorJSON(err)
			}
			var numeric any
			if n, ok := c.Numeric(); ok {
				numeric = fmt.Sprintf("%03d", n)
			}
			return map[string]any{"code": c.Code(), "exponent": fmt.Sprint(c.Exponent()), "numeric": numeric}
		}),
		"money.from_decimal": simple(func(in map[string]any) any {
			c, err := gateway.ParseCurrency(Str(in, "currency"))
			if err != nil {
				panic(err)
			}
			m, err := gateway.MoneyFromDecimal(Str(in, "amount"), c)
			if err != nil {
				return ErrorJSON(err)
			}
			return map[string]any{"result": MoneyJSON(m)}
		}),
		"money.to_decimal": simple(func(in map[string]any) any {
			return map[string]any{"decimal": Money(in["money"]).Decimal()}
		}),
		"status.transition": simple(func(in map[string]any) any {
			from, _ := gateway.ParseStatus(Str(in, "from"))
			to, _ := gateway.ParseStatus(Str(in, "to"))
			return map[string]any{"allowed": from.CanTransitionTo(to)}
		}),
		"status.flags": simple(func(in map[string]any) any {
			s, _ := gateway.ParseStatus(Str(in, "status"))
			return map[string]any{"is_paid": s.IsPaid(), "is_open": s.IsOpen(), "is_unsuccessful": s.IsUnsuccessful()}
		}),
		"error.classify": simple(func(in map[string]any) any {
			e := testError(Obj(in, "error"))
			return map[string]any{"allows_failover": e.AllowsFailover(), "is_ambiguous": e.IsAmbiguous(),
				"is_outage": e.IsOutage(), "is_signature_failure": e.IsSignatureFailure(),
				"webhook_status": fmt.Sprint(e.WebhookStatus())}
		}),
		"scope.parse": simple(func(in map[string]any) any {
			s, err := gateway.ParseScope(Str(in, "value"))
			if err != nil {
				return ErrorJSON(err)
			}
			var owner any
			if id, ok := s.Tenant(); ok {
				owner = id
			} else if s.IsCentral() {
				owner = ""
			}
			return map[string]any{"scope": s.String(), "owner_key": owner}
		}),
		"secret.redact": simple(func(in map[string]any) any {
			var secrets []string
			for _, s := range in["secrets"].([]any) {
				secrets = append(secrets, s.(string))
			}
			var text any
			if t, ok := in["text"].(string); ok {
				text = gateway.RedactText(t, secrets)
			}
			return map[string]any{"value": gateway.RedactedValue(in["value"], secrets), "text": text}
		}),
		"secret.is_sensitive_key": simple(func(in map[string]any) any {
			return map[string]any{"sensitive": gateway.IsSensitiveKey(Str(in, "key"))}
		}),
		"config.env_name": simple(func(in map[string]any) any {
			return map[string]any{"env": gateway.EnvName(Str(in, "name"))}
		}),
		"config.parse": simple(func(in map[string]any) any {
			value := Str(in, "value")
			var parsed any
			switch Str(in, "kind") {
			case "mode":
				if m, err := gateway.ParseMode(value); err == nil {
					parsed = string(m)
				}
			case "amount_policy":
				if p, ok := gateway.ParseAmountPolicy(value); ok {
					parsed = string(p)
				}
			case "storage":
				if s, ok := gateway.ParseStorage(value); ok {
					parsed = string(s)
				}
			default:
				panic("unknown kind")
			}
			return map[string]any{"parsed": parsed}
		}),
		"signature.primitives": simple(func(in map[string]any) any {
			key := func() []byte { return Bytes(in["key"]) }
			msg := func() []byte { return Bytes(in["message"]) }
			switch Str(in, "function") {
			case "hmac_sha256_hex":
				return map[string]any{"output": signature.HMACSHA256Hex(key(), msg())}
			case "hmac_sha256_base64":
				return map[string]any{"output": signature.HMACSHA256Base64(key(), msg())}
			case "hmac_sha512_hex":
				return map[string]any{"output": signature.HMACSHA512Hex(key(), msg())}
			case "hmac_sha3_512_hex":
				return map[string]any{"output": signature.HMACSHA3512Hex(key(), msg())}
			case "sha256_hex":
				return map[string]any{"output": signature.SHA256Hex(msg())}
			case "hex_eq":
				return map[string]any{"equal": signature.HexEq(Str(in, "left"), Str(in, "right"))}
			case "exact_eq":
				return map[string]any{"equal": signature.ExactEq(Str(in, "left"), Str(in, "right"))}
			case "constant_time_eq":
				return map[string]any{"equal": signature.ConstantTimeEq(Bytes(in["left"]), Bytes(in["right"]))}
			case "rfc3986":
				return map[string]any{"output": signature.RFC3986(Str(in, "text"))}
			case "php_urlencode":
				return map[string]any{"output": signature.PHPURLEncode(Str(in, "text"))}
			}
			panic("unknown primitive " + Str(in, "function"))
		}),
	}
}
