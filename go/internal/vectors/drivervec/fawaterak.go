package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fawaterak"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	drivers.Register("fawaterak", func() gateway.Gateway { return fawaterak.New() })
	vectors.RegisterFuncs("signature.fawaterak", map[string]vectors.Func{
		"paid_hash_string": func(in map[string]any) (map[string]any, error) {
			message := fawaterak.PaidHashString(vectors.Str(in, "invoice_id"), vectors.Str(in, "invoice_key"),
				vectors.Str(in, "payment_method"))
			return vectors.Signed(message, in, signature.HMACSHA256Hex), nil
		},
		"expiry_hash_string": func(in map[string]any) (map[string]any, error) {
			message := fawaterak.ExpiryHashString(vectors.Str(in, "reference_id"), vectors.Str(in, "payment_method"))
			return vectors.Signed(message, in, signature.HMACSHA256Hex), nil
		},
	})
}
