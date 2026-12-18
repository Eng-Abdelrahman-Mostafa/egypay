package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paymob"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	vectors.RegisterFuncs("signature.paymob", map[string]vectors.Func{
		"transaction_hmac_string": func(in map[string]any) (map[string]any, error) {
			return vectors.Signed(paymob.TransactionHMACString(in["obj"]), in, signature.HMACSHA512Hex), nil
		},
		"return_hmac_string": func(in map[string]any) (map[string]any, error) {
			return vectors.Signed(paymob.ReturnHMACString(vectors.StringMap(in, "query")), in, signature.HMACSHA512Hex), nil
		},
	})
	vectors.RegisterFuncs("status_map.paymob", map[string]vectors.Func{
		"transaction_status": func(in map[string]any) (map[string]any, error) {
			status, raw := paymob.TransactionStatus(in["obj"])
			return map[string]any{"status": string(status), "raw": raw}, nil
		},
	})
}
