package drivervec

import (
	"context"
	"errors"
	"strconv"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/stripe"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("stripe", func() gateway.Gateway { return stripe.New() })
	vectors.RegisterHandlers(vectors.Handlers{"signature.stripe": stripeSignature})
}

// stripePaypalResult names a verification outcome the way the signature suites do.
func stripePaypalResult(err error) string {
	if err == nil {
		return "verified"
	}
	var e *gateway.Error
	if errors.As(err, &e) {
		switch e.Code {
		case gateway.CodeMissingSignature:
			return "missing_signature"
		case gateway.CodeInvalidSignature:
			return "invalid_signature"
		case gateway.CodeStaleCallback:
			return "stale"
		}
	}
	return "unexpected error: " + err.Error()
}

func stripePaypalExpects(c *vectors.Case, key string) bool {
	m, ok := c.Expected.(map[string]any)
	if !ok {
		return false
	}
	_, ok = m[key]
	return ok
}

// stripeSignature verifies a Stripe-Signature header: {result, signed_at?}.
func stripeSignature(_ context.Context, c *vectors.Case) (any, error) {
	in := c.Input
	var secrets []string
	for _, s := range in["secrets"].([]any) {
		secrets = append(secrets, s.(string))
	}
	var header *string
	if h, ok := in["header"].(string); ok {
		header = &h
	}
	now, err := strconv.ParseInt(vectors.Str(in, "now"), 10, 64)
	if err != nil {
		return nil, err
	}
	tolerance, err := strconv.ParseUint(vectors.Str(in, "tolerance"), 10, 64)
	if err != nil {
		return nil, err
	}
	signedAt, err := stripe.VerifySignature("stripe", header, vectors.Bytes(in["payload_base64"]), secrets, now, tolerance)
	out := map[string]any{"result": stripePaypalResult(err)}
	if err == nil && stripePaypalExpects(c, "signed_at") {
		out["signed_at"] = strconv.FormatInt(signedAt, 10)
	}
	return out, nil
}
