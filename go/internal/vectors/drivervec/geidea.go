package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/geidea"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	drivers.Register("geidea", func() gateway.Gateway { return geidea.New() })
	vectors.RegisterFuncs("signature.geidea", map[string]vectors.Func{
		"session_signature": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"signature": geidea.SessionSignature(vectors.Str(in, "api_password"),
				vectors.Str(in, "public_key"), vectors.Str(in, "amount"), vectors.Str(in, "currency"),
				vectors.Str(in, "reference"), vectors.Str(in, "timestamp"))}, nil
		},
		"callback_string": func(in map[string]any) (map[string]any, error) {
			message := geidea.CallbackString(vectors.Str(in, "public_key"), in["order"], vectors.Str(in, "timestamp"))
			return vectors.Signed(message, in, signature.HMACSHA256Base64), nil
		},
	})
	vectors.RegisterFuncs("status_map.geidea", map[string]vectors.Func{
		"status_of": func(in map[string]any) (map[string]any, error) {
			status, raw := geidea.StatusOf(in["order"])
			return map[string]any{"status": string(status), "raw": raw}, nil
		},
	})
}
