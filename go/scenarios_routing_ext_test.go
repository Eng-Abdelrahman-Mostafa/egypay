package egypay_test

import (
	"testing"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
)

func TestScenarioConcurrency009TwoPaidAttemptsOfOneIntentPayItOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-009")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		routingFakes(h)
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, egpOrder(7000))).In(t)
		first := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("fake"))).In(t)
		second := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("backup"))).In(t)
		attempts := []*egypay.StartedPayment{first, second}

		statuses := make([]int, raceTasks)
		parallel(raceTasks, func(i int) {
			attempt := attempts[i%2]
			webhook := fake.PaidWebhook(attempt.Payment.Reference, gateway.EGPMoney(7000))
			statuses[i] = h.Payments().HandleWebhook(h.Context, attempt.Payment.Provider, webhook).Status
		})
		for _, status := range statuses {
			if status != 200 {
				t.Fatalf("statuses %v", statuses)
			}
		}

		stored := egypaytest.Must(payments.Attempts(h.Context, intent.Reference)).In(t)
		if len(stored) != 2 {
			t.Fatalf("%d attempts", len(stored))
		}
		paid := egypaytest.Must(payments.Intent(h.Context, intent.Reference)).In(t)
		if paid.Status != "paid" || paid.PaidTransactionID == nil {
			t.Fatalf("intent %s, paid by %v", paid.Status, paid.PaidTransactionID)
		}
		var flagged []int64
		for _, attempt := range stored {
			if attempt.Status != gateway.StatusPaid {
				t.Fatalf("attempt %s is %s", attempt.Reference, attempt.Status)
			}
			if attempt.NeedsReview {
				flagged = append(flagged, attempt.ID)
			}
		}
		if len(flagged) != 1 || flagged[0] == *paid.PaidTransactionID {
			t.Fatalf("flagged %v, the intent names %d", flagged, *paid.PaidTransactionID)
		}
	})
}

func TestScenarioSettings002TheRoutingOrderIsASettingPerOwner(t *testing.T) {
	conformance.Scenario(t, "S-SET-002")
	config := func() *egypay.Config {
		return egypaytest.Config(map[string]string{
			"EGYPAY_DRIVERS":       "backup",
			"EGYPAY_BACKUP_DRIVER": "fake",
			"EGYPAY_BACKUP_SECRET": fake.TestSecret,
			"EGYPAY_ROUTE":         "fake,backup",
		})
	}
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.Fake("fake")
		h.Egypay.Fake("backup")
		// The tenant's own accounts for both gateways (its tenant data).
		h.Egypay.SetTenancy(egypay.StaticTenants{"acme": {"drivers": map[string]any{
			"fake":   map[string]any{"secret": fake.TestSecret},
			"backup": map[string]any{"secret": fake.TestSecret},
		}}})
		if _, err := (db.Migrator{DB: h.DB, Migrations: migrations.SettingsTable()}).Migrate(h.DBContext()); err != nil {
			t.Fatalf("settings table: %v", err)
		}
		provider := egypay.NewDatabaseSettings()
		h.Egypay.SetSettingsProviders(provider)
		ctx := h.DBContext()
		acme := gateway.Owner("acme")
		if err := provider.Put(ctx, acme, "egypay", "route", []string{"backup", "fake"}, false); err != nil {
			t.Fatal(err)
		}
		// The central application caps the primary for everyone (a locked value).
		if err := provider.Put(ctx, gateway.CentralOwner, "egypay", "gateways", map[string]any{"fake": map[string]any{"max_minor": 5000}}, true); err != nil {
			t.Fatal(err)
		}
		if values := egypaytest.Must(provider.Load(ctx, acme, "egypay")).In(t); len(values) == 0 {
			t.Fatal("the tenant's settings are empty")
		}

		central := h.Payments().Scope(egypay.ScopeCentral)
		if p := egypaytest.Must(central.CheckoutRouted(h.Context, egpOrder(1000), nil)).In(t).Payment; p.Provider != "fake" {
			t.Fatalf("central 1000 on %s", p.Provider)
		}
		theirs := central.Scope(egypay.TenantScope("acme"))
		if p := egypaytest.Must(theirs.CheckoutRouted(h.Context, egpOrder(1000), nil)).In(t).Payment; p.Provider != "backup" || p.TenantID != "acme" {
			t.Fatalf("acme 1000 on %s (tenant %q)", p.Provider, p.TenantID)
		}
		// Over the central cap: the primary is skipped.
		if p := egypaytest.Must(central.CheckoutRouted(h.Context, egpOrder(6000), nil)).In(t).Payment; p.Provider != "backup" {
			t.Fatalf("central 6000 on %s", p.Provider)
		}
	})
}
