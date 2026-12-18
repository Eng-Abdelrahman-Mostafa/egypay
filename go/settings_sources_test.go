package egypay_test

import (
	"context"
	"testing"
	"time"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

func TestEnvSettingsReadCentralLockedAndTenantValues(t *testing.T) {
	env := egypay.EnvSettingsFrom(map[string]string{
		"EGYPAY__CURRENCY":         "SAR",
		"EGYPAY__LOCKED__MODE":     "live",
		"EGYPAY__MODE":             "sandbox",
		"EGYPAY__ROUTE":            `["paymob","kashier"]`,
		"EGYPAY__TENANT_ACME__FEE": "15",
		"EGYPAY_DEFAULT":           "paymob",
		"OTHER__CURRENCY":          "USD",
	})
	ctx := context.Background()
	central, err := env.Load(ctx, gateway.Owner(""), "egypay")
	if err != nil {
		t.Fatal(err)
	}
	if central["currency"].Value != "SAR" || central["currency"].Locked {
		t.Fatalf("currency %#v", central["currency"])
	}
	if central["mode"].Value != "live" || !central["mode"].Locked {
		t.Fatalf("a locked value wins over the plain one: %#v", central["mode"])
	}
	if route, ok := central["route"].Value.([]any); !ok || len(route) != 2 {
		t.Fatalf("JSON values are parsed: %#v", central["route"])
	}
	if _, ok := central["tenant_acme__fee"]; ok || len(central) != 3 {
		t.Fatalf("tenant values and configuration variables stay out of central values: %#v", central)
	}
	acme, err := env.Load(ctx, gateway.Owner("acme"), "egypay")
	if err != nil {
		t.Fatal(err)
	}
	if len(acme) != 1 || gateway.ValueText(acme["fee"].Value) != "15" {
		t.Fatalf("tenant values %#v", acme)
	}
}

func TestTenantDataIsTheDefaultSettingsProviderUnderTenancy(t *testing.T) {
	e := egypay.New(egypay.DefaultConfig())
	if len(e.SettingsProviders()) != 0 {
		t.Fatal("without tenancy there is no default provider")
	}
	e.SetTenancy(egypay.StaticTenants{"acme": {"default": "kashier"}})
	providers := e.SettingsProviders()
	if len(providers) != 1 {
		t.Fatalf("providers %#v", providers)
	}
	ctx := context.Background()
	values, err := providers[0].Load(ctx, gateway.Owner("acme"), egypay.SettingsGroup)
	if err != nil || values["default"].Value != "kashier" {
		t.Fatalf("tenant data %#v %v", values, err)
	}
	if central, _ := providers[0].Load(ctx, gateway.Owner(""), egypay.SettingsGroup); len(central) != 0 {
		t.Fatalf("central lookups get nothing: %#v", central)
	}
	if missing, err := providers[0].Load(ctx, gateway.Owner("nobody"), egypay.SettingsGroup); err != nil || len(missing) != 0 {
		t.Fatalf("an unknown tenant has nothing: %#v %v", missing, err)
	}
	if other, _ := providers[0].Load(ctx, gateway.Owner("acme"), "shop"); len(other) != 0 {
		t.Fatalf("other groups get nothing: %#v", other)
	}
	e.SetSettingsProviders(settings.NewMemoryProvider())
	if _, ok := e.SettingsProviders()[0].(*settings.MemoryProvider); !ok || len(e.SettingsProviders()) != 1 {
		t.Fatal("registered providers replace the default")
	}
}

type countingProvider struct{ loads int }

func (c *countingProvider) Load(context.Context, gateway.Owner, string) (settings.Values, error) {
	c.loads++
	return settings.Values{"mode": {Value: "live"}}, nil
}

func TestCachedSettingsReuseAnswersUntilForgotten(t *testing.T) {
	inner := &countingProvider{}
	cached := egypay.NewCachedSettings(inner)
	ctx := context.Background()
	for range 3 {
		if v, _ := cached.Load(ctx, gateway.Owner("acme"), "egypay"); v["mode"].Value != "live" {
			t.Fatal(v)
		}
	}
	if inner.loads != 1 {
		t.Fatalf("loads %d", inner.loads)
	}
	_, _ = cached.Load(ctx, gateway.Owner(""), "egypay")
	cached.Forget(gateway.Owner("acme"))
	_, _ = cached.Load(ctx, gateway.Owner("acme"), "egypay")
	_, _ = cached.Load(ctx, gateway.Owner(""), "egypay")
	if inner.loads != 3 {
		t.Fatalf("forgetting one owner keeps the others: loads %d", inner.loads)
	}
	cached.TTL(time.Nanosecond)
	time.Sleep(time.Millisecond)
	_, _ = cached.Load(ctx, gateway.Owner(""), "egypay")
	if inner.loads != 4 {
		t.Fatalf("an expired answer is reloaded: loads %d", inner.loads)
	}
	cached.ForgetAll()
}
