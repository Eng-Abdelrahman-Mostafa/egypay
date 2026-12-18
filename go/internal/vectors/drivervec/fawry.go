package drivervec

import (
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fawry"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
)

func init() {
	drivers.Register("fawry", func() gateway.Gateway { return fawry.New() })
	vectors.RegisterFuncs("signature.fawry", map[string]vectors.Func{
		"notification_string": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"message": fawry.NotificationString(in["payload"])}, nil
		},
		"checkout_string": func(in map[string]any) (map[string]any, error) {
			list, _ := in["items"].([]any)
			items := make([]gateway.Item, 0, len(list))
			for _, raw := range list {
				item := raw.(map[string]any)
				quantity := vectors.Int(item, "quantity")
				items = append(items, gateway.Item{
					ID:        vectors.Str(item, "id"),
					Name:      vectors.Str(item, "name"),
					UnitPrice: vectors.Money(item["unit_price"]),
					Quantity:  uint32(quantity),
				})
			}
			return map[string]any{"message": fawry.CheckoutString(
				vectors.Str(in, "merchant_code"),
				vectors.Str(in, "reference"),
				vectors.Str(in, "profile"),
				vectors.Str(in, "return_url"),
				items,
			)}, nil
		},
	})
	vectors.RegisterFuncs("status_map.fawry", map[string]vectors.Func{
		"status_of": func(in map[string]any) (map[string]any, error) {
			return map[string]any{"status": string(fawry.StatusOf(vectors.Str(in, "raw")))}, nil
		},
	})
}
