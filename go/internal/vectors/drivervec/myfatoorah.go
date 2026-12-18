package drivervec

import (
	"encoding/json"
	"fmt"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/myfatoorah"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("myfatoorah", func() gateway.Gateway { return myfatoorah.New() })
	vectors.RegisterFuncs("signature.myfatoorah", map[string]vectors.Func{
		"webhook_signature": func(in map[string]any) (map[string]any, error) {
			n, ok := in["code"].(json.Number)
			if !ok {
				return nil, fmt.Errorf("`input.code` must be an integer")
			}
			code, err := n.Int64()
			if err != nil {
				return nil, fmt.Errorf("`input.code` must be an integer")
			}
			data := in["data"]
			out := map[string]any{"message": nil}
			if message, ok := myfatoorah.WebhookSignatureString(code, data); ok {
				out["message"] = message
			}
			if key, ok := in["key"].(string); ok {
				out["signature"] = nil
				if sig, ok := myfatoorah.WebhookSignature(key, code, data); ok {
					out["signature"] = sig
				}
			}
			return out, nil
		},
	})
	vectors.RegisterFuncs("status_map.myfatoorah", map[string]vectors.Func{
		"invoice_inquiry": func(in map[string]any) (map[string]any, error) {
			payment := &gateway.PaymentRef{Reference: vectors.Str(in, "reference"), Amount: vectors.Money(in["amount"])}
			if stored, ok := in["provider_reference"].(string); ok {
				payment.ProviderReference = &stored
			}
			inquiry, err := myfatoorah.InvoiceInquiry("myfatoorah", in["invoice"], payment)
			if err != nil {
				return nil, err
			}
			return map[string]any{"status": string(inquiry.Status), "raw": inquiry.RawStatus}, nil
		},
	})
}
