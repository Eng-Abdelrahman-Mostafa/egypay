package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paytabs"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	drivers.Register("paytabs", func() gateway.Gateway { return paytabs.New() })
	vectors.RegisterFuncs("signature.paytabs", map[string]vectors.Func{
		"return_string": func(in map[string]any) (map[string]any, error) {
			return vectors.Signed(paytabs.ReturnString(vectors.StringMap(in, "fields")), in, signature.HMACSHA256Hex), nil
		},
		"ipn": func(in map[string]any) (map[string]any, error) {
			key := vectors.Str(in, "key")
			return map[string]any{"signature": signature.HMACSHA256Hex([]byte(key), vectors.Bytes(in["body"]))}, nil
		},
	})
	vectors.RegisterFuncs("status_map.paytabs", map[string]vectors.Func{
		"status_of": func(in map[string]any) (map[string]any, error) {
			status := paytabs.StatusOf(vectors.Str(in, "response_status"), vectors.Str(in, "tran_type"))
			return map[string]any{"status": string(status)}, nil
		},
	})
}
