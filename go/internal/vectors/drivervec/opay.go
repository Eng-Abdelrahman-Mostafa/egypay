package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/opay"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func init() {
	drivers.Register("opay", func() gateway.Gateway { return opay.New() })
	vectors.RegisterFuncs("signature.opay", map[string]vectors.Func{
		"callback_string": func(in map[string]any) (map[string]any, error) {
			return vectors.Signed(opay.CallbackString(in["payload"]), in, signature.HMACSHA3512Hex), nil
		},
		"sorted": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"json": opay.SortedJSON(in["value"])}, nil
		},
	})
	vectors.RegisterFuncs("status_map.opay", map[string]vectors.Func{
		"status_of": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"status": string(opay.StatusOf(vectors.Str(in, "raw")))}, nil
		},
	})
}
