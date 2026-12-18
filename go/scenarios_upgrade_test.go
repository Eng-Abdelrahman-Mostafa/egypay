package egypay_test

import (
	"context"
	"strings"
	"testing"
	"time"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/testdb"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// migrationsBefore is the schema an earlier release shipped: the migrations named before
// cutoff. The migrations of each release are kept unchanged by name (the reference
// implementation's copies of the 0.1 and 0.2 migrations are identical to its current ones of
// the same name), so a release's schema is a prefix of the current list.
func migrationsBefore(cutoff string) []db.Migration {
	var out []db.Migration
	for _, m := range migrations.All() {
		if m.Name < cutoff {
			out = append(out, m)
		}
	}
	return out
}

// releaseDatabase is a fresh database of engine migrated as release cutoff left it.
func releaseDatabase(t *testing.T, engine, cutoff string) (*db.DB, context.Context) {
	t.Helper()
	if _, ok := testdb.Server(engine); !ok {
		t.Skipf("%s is not configured", engine)
	}
	conn := freshDatabase(t, engine)
	ctx := conn.Context(context.Background())
	migrateWith(t, ctx, conn, migrationsBefore(cutoff))
	return conn, ctx
}

// insertOldPayment stores a 25000 EGP fake payment and its checkout event as an earlier release
// wrote them (ownerColumn is tenant_key before 0.2, tenant_id since).
func insertOldPayment(t *testing.T, ctx context.Context, ownerColumn, tenant, reference, status string) int64 {
	t.Helper()
	now := time.Now().UTC()
	values := db.Values{
		ownerColumn: tenant, "provider": "fake", "driver": "fake", "reference": reference,
		"amount_minor": 25000, "refunded_minor": 0, "currency": "EGP", "status": status,
		"metadata": "{}", "created_at": now, "updated_at": now,
	}
	if err := db.Table(store.Transactions).Insert(ctx, values); err != nil {
		t.Fatalf("insert payment: %v", err)
	}
	type row struct {
		ID int64 `db:"id"`
	}
	found, err := db.Table(store.Transactions).Select("id").WhereEq("reference", reference).First[row](ctx)
	if err != nil {
		t.Fatalf("find payment: %v", err)
	}
	event := db.Values{"payment_transaction_id": found.ID, "to_status": "pending", "source": "checkout", "created_at": now}
	if ownerColumn == "tenant_id" {
		event["tenant_id"] = tenant
	}
	if err := db.Table(store.Events).Insert(ctx, event); err != nil {
		t.Fatalf("insert event: %v", err)
	}
	return found.ID
}

func TestScenarioUpgrade001A01DatabaseUpgradesWithItsPayments(t *testing.T) {
	conformance.Scenario(t, "S-UPG-001")
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			conn, ctx := releaseDatabase(t, engine, "2026_12_18")
			central := insertOldPayment(t, ctx, "tenant_key", "", "pay_old_central", "pending")
			tenant := insertOldPayment(t, ctx, "tenant_key", "7", "pay_old_tenant", "paid")
			now := time.Now().UTC()
			if err := db.Table(store.Receipts).Insert(ctx, db.Values{
				"tenant_key": "", "provider": "fake", "event_key": "evt_old", "status": "processed",
				"attempts": 1, "event": "{}", "created_at": now, "updated_at": now,
			}); err != nil {
				t.Fatalf("insert receipt: %v", err)
			}

			// Upgrade: the harness runs the current migrations; only the newer ones are pending.
			h := egypaytest.New(t, conn, nil)
			type owner struct {
				TenantID string `db:"tenant_id"`
			}
			owners, err := db.Table(store.Events).Select("tenant_id").OrderBy("id").Get[owner](h.DBContext())
			if err != nil {
				t.Fatal(err)
			}
			if len(owners) != 2 || owners[0].TenantID != "" || owners[1].TenantID != "7" {
				t.Fatalf("event owners %+v", owners)
			}

			payments := h.Payments()
			old := find(t, h, "pay_old_central")
			if old.ID != central || old.TenantID != "" || old.NeedsReview {
				t.Fatalf("pay_old_central %+v", old)
			}
			theirs := egypaytest.Must(payments.Scope(egypay.TenantScope("7")).FindOrFail(h.Context, "pay_old_tenant")).In(t)
			if theirs.ID != tenant || theirs.Status != gateway.StatusPaid {
				t.Fatalf("pay_old_tenant %+v", theirs)
			}
			if p := egypaytest.Must(payments.Find(h.Context, "pay_old_tenant")).In(t); p != nil {
				t.Fatal("the central scope sees tenant 7's payment")
			}

			// A 0.1 payment still settles through a webhook.
			response := payments.HandleWebhook(h.Context, "fake", fake.PaidWebhook("pay_old_central", gateway.EGPMoney(25000)))
			expectStatus(t, response.Status, 200, "webhook")
			settled := find(t, h, "pay_old_central")
			if settled.Status != gateway.StatusPaid || settled.Paid == nil || *settled.Paid != gateway.EGPMoney(25000) {
				t.Fatalf("settled %s paid %v", settled.Status, settled.Paid)
			}
			if history := egypaytest.Must(payments.History(h.Context, "pay_old_central")).In(t); len(history) != 2 {
				t.Fatalf("%d history rows", len(history))
			}
			if outbox := egypaytest.Must(payments.Outbox(h.Context, "pay_old_central")).In(t); len(outbox) != 1 {
				t.Fatalf("%d outbox rows", len(outbox))
			}

			// A new payment works next to them.
			if started := h.Checkout(1000); started.Payment.TenantID != "" {
				t.Fatalf("new payment tenant_id %q", started.Payment.TenantID)
			}
			if !strings.HasPrefix(h.Receipts()[0].EventKey, "evt_old") {
				t.Fatalf("receipts %+v", h.Receipts())
			}
		})
	}
}

// oldIntentRequest is CheckoutRequest::new(100000 EGP) with customer country DE and an empty
// reference, serialized as the reference implementation stores an intent's request template.
const oldIntentRequest = `{"reference":"","amount":{"minor":100000,"currency":"EGP"},"description":null,` +
	`"customer":{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"},` +
	`"items":[],"methods":[],"return_url":null,"webhook_url":null,"language":"ar","expires_in":null,` +
	`"metadata":{},"options":{},"idempotency_key":null,"on_behalf_of":null}`

const oldIntentCustomer = `{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"}`

// insertOldIntent stores an open intent as 0.2 wrote it (no routing decision).
func insertOldIntent(t *testing.T, ctx context.Context, reference string) int64 {
	t.Helper()
	now := time.Now().UTC()
	if err := db.Table(store.Intents).Insert(ctx, db.Values{
		"tenant_id": "", "reference": reference, "amount_minor": 100000, "currency": "EGP",
		"status": "open", "customer": oldIntentCustomer, "items": "[]", "metadata": "{}",
		"options": oldIntentRequest, "beneficiary_id": "", "created_at": now, "updated_at": now,
	}); err != nil {
		t.Fatalf("insert intent: %v", err)
	}
	type row struct {
		ID int64 `db:"id"`
	}
	found, err := db.Table(store.Intents).Select("id").WhereEq("reference", reference).First[row](ctx)
	if err != nil {
		t.Fatalf("find intent: %v", err)
	}
	return found.ID
}

func TestScenarioUpgrade002A02DatabaseUpgradesWithItsOpenIntents(t *testing.T) {
	conformance.Scenario(t, "S-UPG-002")
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			conn, ctx := releaseDatabase(t, engine, "2026_12_19")
			id := insertOldIntent(t, ctx, "pi_old_open")
			insertOldPayment(t, ctx, "tenant_id", "", "pay_old_02", "pending")

			// Upgrade: the harness runs the current migrations; only the 0.3 ones are pending.
			h := egypaytest.New(t, conn, nil)
			payments := h.Payments()
			intent := egypaytest.Must(payments.Intent(h.Context, "pi_old_open")).In(t)
			if intent == nil || intent.ID != id || intent.RulesHash != nil {
				t.Fatalf("intent %+v", intent)
			}
			old := find(t, h, "pay_old_02")
			if old.BaseAmount != nil || old.RoutingRule != nil {
				t.Fatalf("pay_old_02 base %v rule %v", old.BaseAmount, old.RoutingRule)
			}

			// With no rules, the old intent routes exactly as before.
			if decision := egypaytest.Must(payments.Decision(h.Context, "pi_old_open")).In(t); decision != nil {
				t.Fatalf("decision %+v", decision)
			}
			for _, option := range egypaytest.Must(payments.Options(h.Context, "pi_old_open")).In(t) {
				if option.Role != nil || option.Rate != nil {
					t.Fatalf("option %+v", option)
				}
			}

			// With rules, it is decided the next time it is used (its stored snapshot was NULL).
			rules, err := routing.ParseRuleSet([]byte(`{ "version": "1", "rules": [
				{ "id": "abroad", "kind": "route",
				  "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
				  "then": { "gateways": [ { "gateway": "fake" } ] } } ] }`))
			if err != nil {
				t.Fatal(err)
			}
			h.Egypay.SetRulesSources(egypay.NewStaticRules().Central(rules))
			started := egypaytest.Must(payments.Execute(h.Context, "pi_old_open", egypay.NewSelection("fake"))).In(t)
			if started.Payment.RoutingRule == nil || *started.Payment.RoutingRule != "abroad" {
				t.Fatalf("routing_rule %v", started.Payment.RoutingRule)
			}
			intent = egypaytest.Must(payments.Intent(h.Context, "pi_old_open")).In(t)
			if intent.Country == nil || *intent.Country != "DE" || intent.RulesHash == nil {
				t.Fatalf("intent after execute: country %v rules_hash %v", intent.Country, intent.RulesHash)
			}
		})
	}
}
