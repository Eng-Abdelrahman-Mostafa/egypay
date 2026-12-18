package egypay_test

import (
	"context"
	"testing"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/testdb"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

const fakeSettingsGroup = "payment_gateway_fake"

// settingsArea migrates the settings table next to egypay's and makes the fake gateway's
// credentials come from settings group payment_gateway_fake (decrypted with the application's
// APP_KEY, which newSettingsCrypt sets): the webhook secret (encrypted), the label, the mode and
// whether it is enabled.
func settingsArea(t *testing.T, h *egypaytest.Harness, provider *egypay.DatabaseSettings, _ *settings.Crypt) {
	t.Helper()
	if _, err := (db.Migrator{DB: h.DB, Migrations: migrations.SettingsTable()}).Migrate(h.DBContext()); err != nil {
		t.Fatalf("settings table: %v", err)
	}
	credentials := egypay.NewSettingsCredentials(provider)
	credentials.Map("fake", settings.NewCredentialMap(fakeSettingsGroup).
		Encrypted("secret", "webhook_secret").
		Field("label", "display_name").
		ModeField("environment").
		EnabledField("is_active"))
	h.Egypay.ResolveCredentialsWith(credentials)
}

func putSetting(t *testing.T, ctx context.Context, provider *egypay.DatabaseSettings, owner gateway.Owner, group, name string, value any) {
	t.Helper()
	if err := provider.Put(ctx, owner, group, name, value, false); err != nil {
		t.Fatalf("put %s.%s: %v", group, name, err)
	}
}

// settingsAppKey is the application key of the Laravel encryption vectors
// (spec/fixtures/laravel-crypt.json), as the settings area of the scenarios specifies.
const settingsAppKey = "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc="

// newSettingsCrypt sets the application key (APP_KEY) the settings reader decrypts with, and
// returns the same key for writing rows as Laravel would.
func newSettingsCrypt(t *testing.T) *settings.Crypt {
	t.Helper()
	t.Setenv("APP_KEY", settingsAppKey)
	t.Setenv("APP_PREVIOUS_KEYS", "")
	t.Setenv("APP_CIPHER", "")
	return egypaytest.Must(settings.NewCrypt(settingsAppKey)).In(t)
}

func TestScenarioSettings001CentralAndTenantAccountsComeFromTheirOwnRows(t *testing.T) {
	conformance.Scenario(t, "S-SET-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.SetTenancy(egypay.StaticTenants{"acme": nil})
		crypt := newSettingsCrypt(t)
		provider := egypay.NewDatabaseSettings()
		settingsArea(t, h, provider, crypt)
		ctx := h.DBContext()
		acme := gateway.Owner("acme")

		// The admin screens wrote these (secrets encrypted with the application key).
		putSetting(t, ctx, provider, gateway.CentralOwner, fakeSettingsGroup, "webhook_secret", egypaytest.Must(crypt.Encrypt(fake.TestSecret)).In(t))
		putSetting(t, ctx, provider, gateway.CentralOwner, fakeSettingsGroup, "environment", "sandbox")
		putSetting(t, ctx, provider, gateway.CentralOwner, fakeSettingsGroup, "is_active", true)
		// Written with Crypt::encryptString (no PHP serialization): read as is.
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "webhook_secret", egypaytest.Must(crypt.EncryptString("acme-secret")).In(t))
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "environment", "production")
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "is_active", "1")
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "display_name", "Acme cards")

		central := h.Payments().Scope(egypay.ScopeCentral)
		theirs := h.Payments().Scope(egypay.TenantScope("acme"))
		driver := egypaytest.Must(theirs.DriverFor(h.Context, acme, "fake")).In(t)
		if !driver.Config().Mode.IsLive() || driver.Config().Label() != "Acme cards" {
			t.Fatalf("acme's driver: mode %s, label %q", driver.Config().Mode, driver.Config().Label())
		}
		centralDriver := egypaytest.Must(central.DriverFor(h.Context, gateway.CentralOwner, "fake")).In(t)
		if centralDriver.Config().Mode.IsLive() {
			t.Fatal("the central driver is live")
		}

		mine := egypaytest.Must(central.Checkout(h.Context, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(1000)))).In(t).Payment.Reference
		theirPayment := egypaytest.Must(theirs.Checkout(h.Context, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(2000)))).In(t).Payment
		if theirPayment.TenantID != "acme" {
			t.Fatalf("acme's payment belongs to %q", theirPayment.TenantID)
		}
		reference := theirPayment.Reference

		// Each webhook verifies with its owner's secret only.
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.PaidWebhook(reference, gateway.EGPMoney(2000))).Code, 401, "central secret to acme")
		signed := fake.Webhook("acme-secret", map[string]any{"reference": reference, "status": "paid", "amount_minor": 2000, "currency": "EGP"})
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", signed).Code, 200, "acme's secret")
		if p := egypaytest.Must(theirs.FindOrFail(h.Context, reference)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("acme's payment %s", p.Status)
		}
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.PaidWebhook(mine, gateway.EGPMoney(1000))).Code, 200, "central")
		if p := egypaytest.Must(central.FindOrFail(h.Context, mine)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("central payment %s", p.Status)
		}

		// Switched off in the admin: no new checkouts.
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "is_active", false)
		_, err := theirs.Checkout(h.Context, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(3000)))
		expectCode(t, err, gateway.CodeUnavailable)

		// A plaintext value where a ciphertext belongs is a configuration error, not a key.
		putSetting(t, ctx, provider, acme, fakeSettingsGroup, "webhook_secret", "not-encrypted")
		_, err = theirs.DriverFor(h.Context, acme, "fake")
		expectCode(t, err, gateway.CodeConfig)
	})
}

// ownDatabaseTenants are tenants each with a database of its own.
type ownDatabaseTenants struct {
	egypay.StaticTenants
	databases map[string]*db.DB
}

func (o ownDatabaseTenants) TenantDatabase(_ context.Context, id string) *db.DB {
	return o.databases[id]
}

func TestScenarioSettings003ATenantAccountInItsOwnDatabaseSettingsTable(t *testing.T) {
	conformance.Scenario(t, "S-SET-003")
	// Database-per-tenant isolation with SQLite files, as the scenario states.
	t.Run("sqlite", func(t *testing.T) {
		h := egypaytest.Fresh(t, "sqlite", nil)
		ctx := context.Background()
		own, _, cleanup, err := testdb.Fresh(ctx, "sqlite", t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(cleanup)
		// egypay's tenant migrations plus the settings table, in the tenant's database.
		tenantMigrations := append(migrations.Tenant(), migrations.SettingsTable()...)
		if _, err := (db.Migrator{DB: own, Migrations: tenantMigrations}).Migrate(migrations.WithTenant(own.Context(ctx), "acme")); err != nil {
			t.Fatalf("tenant migrations: %v", err)
		}
		tenants := ownDatabaseTenants{StaticTenants: egypay.StaticTenants{"acme": nil}, databases: map[string]*db.DB{"acme": own}}
		h.Egypay.SetTenancy(tenants)
		crypt := newSettingsCrypt(t)
		provider := egypay.NewDatabaseSettings().TenantDatabases(tenants)
		settingsArea(t, h, provider, crypt)
		acme := gateway.Owner("acme")
		putSetting(t, h.DBContext(), provider, acme, fakeSettingsGroup, "webhook_secret", egypaytest.Must(crypt.Encrypt("acme-own-db")).In(t))
		putSetting(t, h.DBContext(), provider, acme, fakeSettingsGroup, "environment", "test")
		putSetting(t, h.DBContext(), provider, acme, fakeSettingsGroup, "is_active", true)

		// The rows are in the tenant's database.
		if n := egypaytest.Must(db.Table("settings").Count(own.Context(ctx))).In(t); n != 3 {
			t.Fatalf("settings rows in acme's database: %d", n)
		}
		if n := h.Count("settings"); n != 0 {
			t.Fatalf("settings rows in the central database: %d", n)
		}

		theirs := h.Payments().Scope(egypay.TenantScope("acme"))
		reference := egypaytest.Must(theirs.Checkout(h.Context, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(2500)))).In(t).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.PaidWebhook(reference, gateway.EGPMoney(2500))).Code, 401, "the test secret")
		signed := fake.Webhook("acme-own-db", map[string]any{"reference": reference, "status": "paid", "amount_minor": 2500, "currency": "EGP"})
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", signed).Code, 200, "acme's own secret")
		if p := egypaytest.Must(theirs.FindOrFail(h.Context, reference)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioSettings004MyFatoorahCredentialsComeFromTheSettingsTable(t *testing.T) {
	conformance.Scenario(t, "S-SET-004")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		const group = "payment_gateway_myfatoorah"
		crypt := newSettingsCrypt(t)
		provider := egypay.NewDatabaseSettings()
		if _, err := (db.Migrator{DB: h.DB, Migrations: migrations.SettingsTable()}).Migrate(h.DBContext()); err != nil {
			t.Fatalf("settings table: %v", err)
		}
		credentials := egypay.NewSettingsCredentials(provider)
		credentials.Map("myfatoorah", settings.NewCredentialMap(group).
			Encrypted("api_key", "token").
			Encrypted("webhook_secret", "webhook_secret").
			Field("country", "country").
			ModeField("environment").
			EnabledField("is_active"))
		h.Egypay.ResolveCredentialsWith(credentials)
		ctx := h.DBContext()
		for _, row := range [][2]any{
			{"token", egypaytest.Must(crypt.Encrypt("mf-token")).In(t)},
			{"webhook_secret", egypaytest.Must(crypt.Encrypt("mf-secret")).In(t)},
			{"country", "SAU"},
			{"environment", "production"},
			{"is_active", true},
		} {
			putSetting(t, ctx, provider, gateway.CentralOwner, group, row[0].(string), row[1])
		}
		payments := h.Payments().Scope(egypay.ScopeCentral)
		config := egypaytest.Must(payments.DriverFor(h.Context, gateway.CentralOwner, "myfatoorah")).In(t).Config()
		if !config.Mode.IsLive() || !config.IsEnabled() {
			t.Fatalf("mode %s enabled %v", config.Mode, config.IsEnabled())
		}
		if country, _ := config.Get("country"); country != "SAU" {
			t.Fatalf("country %q", country)
		}
		if key, err := config.Secret("api_key"); err != nil || key != "mf-token" {
			t.Fatalf("api_key %q %v", key, err)
		}
		if secret, err := config.Secret("webhook_secret"); err != nil || secret != "mf-secret" {
			t.Fatalf("webhook_secret %q %v", secret, err)
		}
	})
}

func TestDatabaseSettingsKeepLocksAndTenantRowsApart(t *testing.T) {
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		if _, err := (db.Migrator{DB: h.DB, Migrations: migrations.SettingsTable()}).Migrate(h.DBContext()); err != nil {
			t.Fatalf("settings table: %v", err)
		}
		provider := egypay.NewDatabaseSettings().Connection(h.DB)
		ctx := h.Context
		if err := provider.Put(ctx, gateway.CentralOwner, "egypay", "gateways", map[string]any{"fake": map[string]any{"max_minor": 5000}}, true); err != nil {
			t.Fatal(err)
		}
		putSetting(t, ctx, provider, gateway.Owner("acme"), "egypay", "route", []any{"backup", "fake"})
		putSetting(t, ctx, provider, gateway.Owner("acme"), "egypay", "route", []any{"fake"})
		putSetting(t, ctx, provider, gateway.Owner("acme"), "egypay", "route", []any{"fake"})
		central := egypaytest.Must(provider.Load(ctx, gateway.CentralOwner, "egypay")).In(t)
		if v := central["gateways"]; !v.Locked || string(gateway.MustJSON(v.Value)) != `{"fake":{"max_minor":5000}}` || len(central) != 1 {
			t.Fatalf("central %#v", central)
		}
		acme := egypaytest.Must(provider.Load(ctx, gateway.Owner("acme"), "egypay")).In(t)
		if v := acme["route"]; v.Locked || string(gateway.MustJSON(v.Value)) != `["fake"]` || len(acme) != 1 {
			t.Fatalf("acme %#v", acme)
		}
		if n := egypaytest.Must(db.Table("settings").WhereEq("group", "tenant:acme:egypay").Count(h.DBContext())).In(t); n != 1 {
			t.Fatalf("acme's rows in the central table %d", n)
		}
		if err := provider.Forget(ctx, gateway.Owner("acme"), "egypay", "route"); err != nil {
			t.Fatal(err)
		}
		if acme := egypaytest.Must(provider.Load(ctx, gateway.Owner("acme"), "egypay")).In(t); len(acme) != 0 {
			t.Fatalf("after forgetting %#v", acme)
		}
	})
}
