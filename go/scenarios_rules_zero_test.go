package egypay_test

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fees"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
)

// zeroRulesPin is the record of the 0.2 routing code (before routing rules existed), shared with
// the Rust test that wrote it.
const zeroRulesPin = "../rust/tests/fixtures/zero_rules_0_2.json"

func zeroRulesArea() *egypay.Config {
	return egypay.FromEnv(egypay.MapEnv(mergeEnv(egypaytest.Env(), map[string]string{
		"EGYPAY_DRIVERS":          "backup,spare,extra",
		"EGYPAY_BACKUP_DRIVER":    "fake",
		"EGYPAY_BACKUP_SECRET":    fake.TestSecret,
		"EGYPAY_BACKUP_LABEL":     "Backup cards",
		"EGYPAY_BACKUP_MAX_MINOR": "30000",
		"EGYPAY_SPARE_DRIVER":     "fake",
		"EGYPAY_SPARE_SECRET":     fake.TestSecret,
		"EGYPAY_SPARE_ENABLED":    "false",
		"EGYPAY_EXTRA_DRIVER":     "fake",
		"EGYPAY_EXTRA_SECRET":     fake.TestSecret,
		"EGYPAY_EXTRA_METHODS":    "card",
		"EGYPAY_ROUTE":            "fake,backup",
	})))
}

func optionRecord(o egypay.GatewayOption) map[string]any {
	return map[string]any{
		"gateway": o.Gateway, "driver": o.Driver, "label": o.Label, "logo": o.Logo, "method": o.Method,
		"total": o.Total, "surcharge": o.Surcharge, "fees": o.Fees, "min": o.Min, "max": o.Max,
		"available": o.Available, "reason": o.Reason, "provider_method": o.ProviderMethod,
		"provider_charge": o.ProviderCharge, "provider_label": o.ProviderLabel,
	}
}

func optionRecords(options []egypay.GatewayOption) []any {
	out := make([]any, 0, len(options))
	for _, o := range options {
		out = append(out, optionRecord(o))
	}
	return out
}

func startedRecord(started *egypay.StartedPayment, err error) map[string]any {
	if err != nil {
		return map[string]any{"error": err.Error()}
	}
	skipped := make([]any, 0, len(started.Skipped))
	for _, s := range started.Skipped {
		skipped = append(skipped, map[string]any{"gateway": s.Gateway, "reason": s.Reason, "stored": s.Reference != nil})
	}
	return map[string]any{
		"provider": started.Payment.Provider, "amount": started.Payment.Amount, "method": started.Payment.Method,
		"replayed": started.Replayed, "skipped": skipped,
	}
}

// normalized round-trips a value through JSON so records compare by their JSON form.
func normalized(t *testing.T, v any) any {
	t.Helper()
	data, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	var out any
	if err := json.Unmarshal(data, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestScenarioRules013ZeroRulesReproduce02(t *testing.T) {
	conformance.Scenario(t, "S-RULE-013")
	pinned, err := os.ReadFile(zeroRulesPin)
	if err != nil {
		t.Fatalf("the 0.2 pin: %v", err)
	}
	var expected any
	if err := json.Unmarshal(pinned, &expected); err != nil {
		t.Fatal(err)
	}
	egypaytest.Engines(t, zeroRulesArea, func(t *testing.T, h *egypaytest.Harness) {
		h.Fake = h.Egypay.Fake("fake")
		primary := h.Fake
		for _, name := range []string{"backup", "spare", "extra"} {
			h.Egypay.Fake(name)
		}
		h.Egypay.SetFees(fees.NewSchedule().
			Surcharge(fees.Fixed(500).ForProvider("backup").ForMethod("card")).
			Gateway(fees.PercentBps(200).Named("card processing")))
		payments := h.Payments()
		record := map[string]any{}

		picker := func(amount gateway.Money) []any {
			intent := egypaytest.Must(payments.CreateIntent(h.Context, gateway.NewCheckoutRequest(amount))).In(t)
			return optionRecords(egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t))
		}
		record["picker_200"] = picker(gateway.EGPMoney(20000))
		record["picker_500"] = picker(gateway.EGPMoney(50000))
		record["picker_usd"] = picker(usd(1000))

		routed := func(amount gateway.Money) map[string]any {
			return startedRecord(payments.CheckoutRouted(h.Context, gateway.NewCheckoutRequest(amount), nil))
		}
		record["routed"] = routed(gateway.EGPMoney(10000))
		record["routed_usd"] = routed(usd(1000))
		primary.FailCheckouts(gateway.ErrConnectionRefused("fake"))
		record["routed_failover"] = routed(gateway.EGPMoney(12000))
		record["routed_over_max"] = routed(gateway.EGPMoney(40000))

		var executed []any
		for _, choice := range []egypay.Selection{
			egypay.NewSelection("backup").WithMethod(gateway.Card),
			egypay.NewSelection("extra"),
			egypay.NewSelection("extra").WithMethod(gateway.Card),
			egypay.NewSelection("spare"),
			egypay.NewSelection("paymob"),
			egypay.NewSelection("nope"),
		} {
			intent := egypaytest.Must(payments.CreateIntent(h.Context, gateway.NewCheckoutRequest(gateway.EGPMoney(20000)))).In(t)
			executed = append(executed, startedRecord(payments.Execute(h.Context, intent.Reference, choice)))
		}
		record["execute"] = executed

		actual := normalized(t, record)
		if !reflect.DeepEqual(actual, expected) {
			for key, want := range expected.(map[string]any) {
				if got := actual.(map[string]any)[key]; !reflect.DeepEqual(got, want) {
					g, _ := json.MarshalIndent(got, "", "  ")
					w, _ := json.MarshalIndent(want, "", "  ")
					t.Errorf("%s differs from 0.2:\ngot  %s\nwant %s", key, g, w)
				}
			}
			got, _ := json.MarshalIndent(actual, "", "  ")
			t.Fatalf("zero rules must behave as 0.2:\n%s", got)
		}
	})
}
