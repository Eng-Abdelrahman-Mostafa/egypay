package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/kashier"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	drivers.Register("kashier", func() gateway.Gateway { return kashier.New() })
	vectors.RegisterFuncs("signature.kashier", map[string]vectors.Func{
		"order_hash": func(in map[string]any) (map[string]any, error) {
			var customer *string
			if v, ok := vectors.OptStr(in, "customer_reference"); ok {
				customer = &v
			}
			return map[string]any{"signature": kashier.OrderHash(
				vectors.Str(in, "api_key"),
				vectors.Str(in, "merchant_id"),
				vectors.Str(in, "order"),
				vectors.Str(in, "amount"),
				vectors.Str(in, "currency"),
				customer,
			)}, nil
		},
		"tokenization_hash": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"signature": kashier.TokenizationHash(
				vectors.Str(in, "api_key"),
				vectors.Str(in, "merchant_id"),
				vectors.Str(in, "customer_reference"),
			)}, nil
		},
		"webhook_signature_string": func(in map[string]any) (map[string]any, error) {
			return vectors.Signed(kashier.WebhookSignatureString(in["data"]), in, signature.HMACSHA256Hex), nil
		},
	})
	vectors.RegisterFuncs("status_map.kashier", map[string]vectors.Func{
		"status_of": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"status": string(kashier.StatusOf(vectors.Str(in, "raw")))}, nil
		},
		"operation_status": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"operation_status": string(kashier.OperationStatus(in["body"]))}, nil
		},
	})
}
