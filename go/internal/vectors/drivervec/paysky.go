package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paysky"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("paysky", func() gateway.Gateway { return paysky.New() })
	vectors.RegisterFuncs("signature.paysky", map[string]vectors.Func{
		"secure_hash": func(in map[string]any) (map[string]any, error) {
			hash, err := paysky.SecureHash(vectors.Str(in, "secret_hex"), vectors.StringMap(in, "fields"))
			if err != nil {
				return nil, err
			}
			return map[string]any{"signature": hash}, nil
		},
	})
}
