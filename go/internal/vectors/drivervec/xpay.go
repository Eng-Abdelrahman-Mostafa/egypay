package drivervec

import (
	"fmt"
	"strconv"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/xpay"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("xpay", func() gateway.Gateway { return xpay.New() })
	vectors.RegisterFuncs("signature.xpay", map[string]vectors.Func{
		"signature_header": func(in map[string]any) (map[string]any, error) {
			timestamp, err := strconv.ParseInt(vectors.Str(in, "timestamp"), 10, 64)
			if err != nil {
				return nil, fmt.Errorf("`timestamp` must be an integer")
			}
			header := xpay.SignatureHeaderFor(vectors.Str(in, "secret"), timestamp, vectors.Bytes(in["body"]))
			return map[string]any{"header": header}, nil
		},
		"signed_payload": func(in map[string]any) (map[string]any, error) {
			payload := xpay.SignedPayload(vectors.Str(in, "timestamp"), vectors.Bytes(in["body"]))
			return map[string]any{"payload": string(payload)}, nil
		},
		"parse_signature_header": func(in map[string]any) (map[string]any, error) {
			timestamp, signatures, ok := xpay.ParseSignatureHeader(vectors.Str(in, "header"))
			if !ok {
				return map[string]any{"parsed": nil}, nil
			}
			return map[string]any{"parsed": map[string]any{"timestamp": timestamp, "v1": signatures}}, nil
		},
	})
	vectors.RegisterFuncs("status_map.xpay", map[string]vectors.Func{
		"session_status": func(in map[string]any) (map[string]any, error) {
			status := xpay.SessionStatus(vectors.Str(in, "status"), vectors.Str(in, "payment_status"))
			return map[string]any{"status": string(status)}, nil
		},
	})
}
