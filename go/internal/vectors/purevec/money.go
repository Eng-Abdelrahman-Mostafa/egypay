package purevec

import (
	"context"
	"fmt"
	"strconv"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/circuit"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fees"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	vectors.RegisterHandlers(vectors.Handlers{
		"fx.convert":       fxConvert,
		"fx.refund_share":  fxRefundShare,
		"fees.fee":         feesFee,
		"fees.quote":       feesQuote,
		"circuit.sequence": circuitSequence,
	})
}

func fxResult(money gateway.Money, err error) any {
	if err != nil {
		if e, ok := err.(fx.Error); ok {
			return map[string]any{"error": e.Code()}
		}
		return nil
	}
	return vectors.MoneyJSON(money)
}

func fxConvert(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	rate, err := decode[fx.Rate](input["rate"])
	if err != nil {
		return nil, err
	}
	rounding, err := fx.ParseRounding(vectors.Str(input, "rounding"))
	if err != nil {
		return nil, err
	}
	markup, err := strconv.ParseUint(vectors.Str(input, "markup_bps"), 10, 32)
	if err != nil {
		return nil, err
	}
	step, err := strconv.ParseInt(vectors.Str(input, "step"), 10, 64)
	if err != nil {
		return nil, err
	}
	return fxResult(fx.Convert(vectors.Money(input["base"]), rate, rounding, uint32(markup), step)), nil
}

func fxRefundShare(_ context.Context, c *vectors.Case) (any, error) {
	in := c.Input
	m := func(key string) gateway.Money { return vectors.Money(in[key]) }
	return fxResult(fx.RefundShare(m("base_total"), m("presentment_total"), m("base_refund"),
		m("base_refunded_before"), m("presentment_refunded_before"))), nil
}

// feeRule reads a rule whose numbers are decimal strings.
func feeRule(value any) fees.Rule {
	v, _ := value.(map[string]any)
	rule := fees.Rule{}
	if s, ok := v["bps"].(string); ok {
		n, err := strconv.ParseUint(s, 10, 32)
		if err != nil {
			panic(err)
		}
		rule.Bps = uint32(n)
	}
	if _, ok := v["fixed_minor"].(string); ok {
		rule.FixedMinor = vectors.Int(v, "fixed_minor")
	}
	optInt := func(key string) *int64 {
		if _, ok := v[key].(string); ok {
			n := vectors.Int(v, key)
			return &n
		}
		return nil
	}
	optStr := func(key string) *string {
		if s, ok := v[key].(string); ok {
			return &s
		}
		return nil
	}
	rule.MinMinor, rule.MaxMinor = optInt("min_minor"), optInt("max_minor")
	rule.Provider, rule.Currency, rule.Method, rule.Name = optStr("provider"), optStr("currency"), optStr("method"), optStr("name")
	return rule
}

func feeRules(value any) []fees.Rule {
	items, _ := value.([]any)
	out := []fees.Rule{}
	for _, item := range items {
		out = append(out, feeRule(item))
	}
	return out
}

func feesFee(_ context.Context, c *vectors.Case) (any, error) {
	fee := feeRule(c.Input["rule"]).Fee(vectors.Money(c.Input["amount"]))
	return map[string]any{"fee": vectors.MoneyJSON(fee)}, nil
}

func feesQuote(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	schedule := fees.NewSchedule()
	raw, _ := input["schedule"].(map[string]any)
	for _, rule := range feeRules(raw["gateway"]) {
		schedule.Gateway(rule)
	}
	for _, rule := range feeRules(raw["commission"]) {
		schedule.Commission(rule)
	}
	for _, rule := range feeRules(raw["surcharge"]) {
		schedule.Surcharge(rule)
	}
	amount := vectors.Money(input["amount"])
	method, _ := input["method"].(string)
	provider := vectors.Str(input, "provider")
	paidFromBalance, _ := input["paid_from_balance"].(bool)
	quote := schedule.Quote(provider, amount, method, paidFromBalance)
	return map[string]any{
		"quote":     vectors.ToVector(quote),
		"surcharge": vectors.MoneyJSON(schedule.SurchargeFor(provider, amount, method)),
	}, nil
}

// testError builds an error of a code from the closed vocabulary (errors.md).
func testError(v map[string]any) *gateway.Error {
	driver := "x"
	if d, ok := v["driver"].(string); ok {
		driver = d
	}
	flag := func(k string) bool { b, _ := v[k].(bool); return b }
	switch vectors.Str(v, "code") {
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
			n, err := strconv.Atoi(s)
			if err != nil {
				panic(err)
			}
			status = n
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
	panic("unknown error code " + vectors.Str(v, "code"))
}

// circuitSequence drives a breaker step by step. cooldown is zero (the half-open state comes at
// once) or long (it never comes during the case); the clock is frozen.
func circuitSequence(ctx context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	var cooldown time.Duration
	switch vectors.Str(input, "cooldown") {
	case "zero":
	case "long":
		cooldown = time.Hour
	default:
		return nil, fmt.Errorf("unknown cooldown %s", vectors.Str(input, "cooldown"))
	}
	threshold, err := strconv.ParseUint(vectors.Str(input, "threshold"), 10, 32)
	if err != nil {
		return nil, err
	}
	ctx = gateway.WithTime(ctx, time.Date(2026, 12, 18, 12, 0, 0, 0, time.UTC))
	breaker := circuit.New(uint32(threshold), cooldown)
	closed := []bool{}
	steps, _ := input["steps"].([]any)
	for _, raw := range steps {
		step, _ := raw.(map[string]any)
		owner, _ := step["owner"].(string)
		name := vectors.Str(step, "gateway")
		switch vectors.Str(step, "do") {
		case "record":
			if code, ok := step["error"].(map[string]any); ok {
				breaker.Record(ctx, owner, name, testError(code))
			} else {
				breaker.Record(ctx, owner, name, nil)
			}
		case "check":
			closed = append(closed, breaker.IsClosed(ctx, owner, name))
		default:
			return nil, fmt.Errorf("unknown step %s", vectors.Str(step, "do"))
		}
	}
	return map[string]any{"closed": closed}, nil
}
