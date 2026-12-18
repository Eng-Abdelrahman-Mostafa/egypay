package egypay_test

import (
	"context"
	"go.laravel.com/laraveltest"
	"log/slog"
	"slices"
	"sync"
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
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// isolatedTenants is a tenancy with a database per tenant: each tenant's egypay data and its
// own database.
type isolatedTenants struct {
	data      map[string]map[string]any
	databases map[string]*db.DB
}

func (s *isolatedTenants) Tenant(_ context.Context, id string) (map[string]any, bool, error) {
	data, ok := s.data[id]
	return data, ok, nil
}

func (s *isolatedTenants) Tenants(context.Context) ([]string, error) {
	ids := make([]string, 0, len(s.data))
	for id := range s.data {
		ids = append(ids, id)
	}
	slices.Sort(ids)
	return ids, nil
}

func (s *isolatedTenants) TenantDatabase(_ context.Context, id string) *db.DB { return s.databases[id] }

// sighting is who saw a PaymentSucceeded: the payment's owner and the tenant the listener ran
// in ("" outside any tenant).
type sighting struct{ owner, scope string }

// scopeListener records the owner and tenant scope of every PaymentSucceeded.
type scopeListener struct {
	mu   sync.Mutex
	seen map[string][]sighting
}

func newScopeListener() *scopeListener { return &scopeListener{seen: map[string][]sighting{}} }

func (l *scopeListener) Dispatch(ctx context.Context, event any) error {
	if e, ok := event.(egypay.PaymentSucceeded); ok {
		scope, _ := egypay.CurrentTenant(ctx)
		l.mu.Lock()
		defer l.mu.Unlock()
		l.seen[e.Payment.Reference] = append(l.seen[e.Payment.Reference], sighting{e.Payment.TenantID, scope})
	}
	return nil
}

// of is who saw reference succeed, sorted.
func (l *scopeListener) of(reference string) []sighting {
	l.mu.Lock()
	defer l.mu.Unlock()
	out := slices.Clone(l.seen[reference])
	slices.SortFunc(out, func(a, b sighting) int {
		if a.owner != b.owner {
			if a.owner < b.owner {
				return -1
			}
			return 1
		}
		if a.scope < b.scope {
			return -1
		}
		if a.scope > b.scope {
			return 1
		}
		return 0
	})
	return out
}

// freshDatabase is a fresh database of engine, dropped when the test ends.
func freshDatabase(t *testing.T, engine string) *db.DB {
	t.Helper()
	conn, _, cleanup, err := testdb.Fresh(context.Background(), engine, t.TempDir())
	if err != nil {
		t.Fatalf("open %s: %v", engine, err)
	}
	t.Cleanup(cleanup)
	return conn
}

func migrateWith(t *testing.T, ctx context.Context, conn *db.DB, list []db.Migration) {
	t.Helper()
	if _, err := (db.Migrator{DB: conn, Migrations: list}).Migrate(conn.Context(ctx)); err != nil {
		t.Fatalf("migrate: %v", err)
	}
}

func tableRows(t *testing.T, ctx context.Context, conn *db.DB, table string) int {
	t.Helper()
	n, err := db.Table(table).Count(conn.Context(ctx))
	if err != nil {
		t.Fatalf("count %s: %v", table, err)
	}
	return n
}

// databasePerTenant is a manager with a central database and tenant acme's own database (fake
// secret "tenant-secret"), the fake driver faked, events going to listener. migrateCentral and
// migrateTenant run egypay's migrations there (the tenant's as tenant migrations).
type databasePerTenant struct {
	e        *egypay.Egypay
	central  *db.DB
	acme     *db.DB
	listener *scopeListener
	ctx      context.Context
}

func newDatabasePerTenant(t *testing.T, engine string, env map[string]string, migrateCentral, migrateTenant bool) *databasePerTenant {
	t.Helper()
	if _, ok := testdb.Server(engine); !ok {
		t.Skipf("%s is not configured", engine)
	}
	ctx := egypaytest.NewClock(time.Date(2026, 1, 15, 10, 0, 0, 0, time.UTC)).Context(context.Background())
	central := freshDatabase(t, engine)
	acme := freshDatabase(t, engine)
	if migrateCentral {
		migrateWith(t, ctx, central, migrations.Central())
	}
	if migrateTenant {
		migrateWith(t, migrations.WithTenant(ctx, "acme"), acme, migrations.Tenant())
	}
	listener := newScopeListener()
	tenants := &isolatedTenants{
		data:      map[string]map[string]any{"acme": {"default": "fake", "drivers": map[string]any{"fake": map[string]any{"secret": "tenant-secret"}}}},
		databases: map[string]*db.DB{"acme": acme},
	}
	e := egypay.New(egypaytest.Config(env)).SetDatabase(central).SetEvents(listener).
		SetLogger(slog.New(slog.DiscardHandler)).SetTenancy(tenants)
	e.Fake("fake")
	return &databasePerTenant{e: e, central: central, acme: acme, listener: listener, ctx: ctx}
}

func hasTable(ctx context.Context, conn *db.DB, table string) bool {
	_, err := db.Table(table).Count(conn.Context(ctx))
	return err == nil
}

func TestScenarioTenancy003CheckoutInATenantUsesTheCentralTables(t *testing.T) {
	conformance.Scenario(t, "S-TEN-003")
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			d := newDatabasePerTenant(t, engine, nil, true, false)
			if d.e.Config().Storage != gateway.StorageCentral {
				t.Fatalf("storage %s", d.e.Config().Storage)
			}
			// Inside acme, whose context is bound to acme's own database.
			acme := egypay.WithTenant(d.acme.Context(d.ctx), "acme")
			payments := d.e.Payments()
			started := egypaytest.Must(payments.Checkout(acme, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(7500)))).In(t)
			if started.Payment.TenantID != "acme" {
				t.Fatalf("tenant_id %q", started.Payment.TenantID)
			}
			found := egypaytest.Must(payments.Find(acme, started.Payment.Reference)).In(t)
			if found == nil || found.ID != started.Payment.ID {
				t.Fatalf("found %v", found)
			}
			if n := tableRows(t, d.ctx, d.central, store.Transactions); n != 1 {
				t.Fatalf("central payment_transactions %d", n)
			}
			if hasTable(d.ctx, d.acme, store.Transactions) {
				t.Fatal("acme's database has egypay's tables")
			}
		})
	}
}

func TestScenarioTenancy004ScopedStorageFollowsTheTenantConnection(t *testing.T) {
	conformance.Scenario(t, "S-TEN-004")
	// Leaving the migrations out of the central ones selects scoped storage.
	client := newApp(t, &egypay.Package{WithoutMigrations: true})
	if storage := egypay.From(client.Context()).Config().Storage; storage != gateway.StorageScoped {
		t.Fatalf("without migrations, storage is %s", storage)
	}
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			d := newDatabasePerTenant(t, engine, map[string]string{"EGYPAY_STORAGE": "scoped"}, false, true)
			acme := egypay.WithTenant(d.ctx, "acme")
			started := egypaytest.Must(d.e.Payments().Checkout(acme, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(7500)))).In(t)
			if started.Payment.TenantID != "acme" {
				t.Fatalf("tenant_id %q", started.Payment.TenantID)
			}
			if n := tableRows(t, d.ctx, d.acme, store.Transactions); n != 1 {
				t.Fatalf("acme's payment_transactions %d", n)
			}
			if hasTable(d.ctx, d.central, store.Transactions) {
				t.Fatal("the central database has egypay's tables")
			}
			// Its webhook settles it in acme's database.
			webhook := fake.Webhook("tenant-secret", map[string]any{"event_id": "evt_" + started.Payment.Reference,
				"reference": started.Payment.Reference, "status": "paid", "amount_minor": 7500, "currency": "EGP"})
			response := d.e.Payments().Scope(egypay.TenantScope("acme")).HandleWebhook(acme, "fake", webhook)
			expectStatus(t, response.Status, 200, "tenant webhook")
			if p := egypaytest.Must(d.e.Payments().FindOrFail(acme, started.Payment.Reference)).In(t); p.Status != gateway.StatusPaid {
				t.Fatalf("payment %s", p.Status)
			}
			if n := tableRows(t, d.ctx, d.acme, store.Receipts); n != 1 {
				t.Fatalf("acme's receipts %d", n)
			}
		})
	}
}

func TestScenarioTenancy005StorageComesFromTheEnvironment(t *testing.T) {
	conformance.Scenario(t, "S-TEN-005")
	if storage := egypay.FromEnv(egypay.MapEnv(map[string]string{"EGYPAY_STORAGE": "scoped"})).Storage; storage != gateway.StorageScoped {
		t.Fatalf("storage %s", storage)
	}
	// And through an application: the package reads the application's environment.
	client := newApp(t, nil, laraveltest.Env(map[string]string{"EGYPAY_STORAGE": "scoped"}))
	if storage := egypay.From(client.Context()).Config().Storage; storage != gateway.StorageScoped {
		t.Fatalf("application storage %s", storage)
	}
}

func TestScenarioTenancy006CentralStorageIsTheDefault(t *testing.T) {
	conformance.Scenario(t, "S-TEN-006")
	if storage := egypay.FromEnv(egypay.MapEnv(map[string]string{})).Storage; storage != gateway.StorageCentral {
		t.Fatalf("storage %s", storage)
	}
	if storage := egypaytest.Config().Storage; storage != gateway.StorageCentral {
		t.Fatalf("test storage %s", storage)
	}
	client := newApp(t, nil)
	if storage := egypay.From(client.Context()).Config().Storage; storage != gateway.StorageCentral {
		t.Fatalf("application storage %s", storage)
	}
}

// collectFor checks out 40000 centrally on acme's behalf.
func collectFor(t *testing.T, ctx context.Context, central *egypay.Payments) string {
	t.Helper()
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(40000))
	request.OnBehalfOf = gateway.Ptr("acme")
	started := egypaytest.Must(central.Checkout(ctx, "fake", request)).In(t)
	if started.Payment.BeneficiaryID != "acme" {
		t.Fatalf("beneficiary_id %q", started.Payment.BeneficiaryID)
	}
	return started.Payment.Reference
}

func expectSightings(t *testing.T, got []sighting) {
	t.Helper()
	want := []sighting{{"", ""}, {"acme", "acme"}}
	if !slices.Equal(got, want) {
		t.Fatalf("PaymentSucceeded seen by %v, want %v", got, want)
	}
}

func TestScenarioOnBehalf001MirroredAndAnnouncedInTheTenantScope(t *testing.T) {
	conformance.Scenario(t, "S-BEHALF-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		listener := newScopeListener()
		h.Egypay.SetEvents(listener).SetTenancy(egypay.StaticTenants{"acme": nil})
		central := h.Payments().Scope(egypay.ScopeCentral)
		reference := collectFor(t, h.Context, central)
		theirs := central.Scope(egypay.TenantScope("acme"))
		mirror := egypaytest.Must(theirs.FindOrFail(h.Context, reference)).In(t)
		if !mirror.IsMirror() || mirror.Status != gateway.StatusPending || mirror.MirrorOf == nil || *mirror.MirrorOf != reference {
			t.Fatalf("mirror %+v", mirror)
		}

		paid := fake.PaidWebhook(reference, gateway.EGPMoney(40000))
		expectStatus(t, central.HandleWebhook(h.Context, "fake", paid).Status, 200, "central webhook")
		if p := egypaytest.Must(central.FindOrFail(h.Context, reference)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("central payment %s", p.Status)
		}
		if p := egypaytest.Must(theirs.FindOrFail(h.Context, reference)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("mirror %s", p.Status)
		}
		expectSightings(t, listener.of(reference))

		// The mirror can't be settled, refunded or marked on its own.
		expectStatus(t, theirs.HandleWebhook(h.Context, "fake", paid).Status, 401, "tenant webhook (no fake account)")
		_, err := theirs.Refund(h.Context, reference, refundOf(100, ""))
		expectCode(t, err, gateway.CodeInvalidState)
		_, err = theirs.Mark(h.Context, reference, gateway.StatusRefunded, "no")
		expectCode(t, err, gateway.CodeInvalidState)

		// A central refund reaches the mirror.
		egypaytest.Must(central.Refund(h.Context, reference, refundOf(40000, ""))).In(t)
		if p := egypaytest.Must(theirs.FindOrFail(h.Context, reference)).In(t); p.Status != gateway.StatusRefunded {
			t.Fatalf("mirror after the refund %s", p.Status)
		}
		expectSightings(t, listener.of(reference))
	})
}

func TestScenarioOnBehalf002OnlyTheCentralApplicationCollects(t *testing.T) {
	conformance.Scenario(t, "S-BEHALF-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.SetTenancy(egypay.StaticTenants{"acme": nil})
		central := h.Payments().Scope(egypay.ScopeCentral)
		request := gateway.NewCheckoutRequest(gateway.EGPMoney(1000))
		request.OnBehalfOf = gateway.Ptr("999999")
		_, err := central.Checkout(h.Context, "fake", request)
		expectCode(t, err, gateway.CodeNotFound)

		request = gateway.NewCheckoutRequest(gateway.EGPMoney(1000))
		request.OnBehalfOf = gateway.Ptr("acme")
		_, err = central.Scope(egypay.TenantScope("acme")).Checkout(egypay.WithTenant(h.Context, "acme"), "fake", request)
		expectCode(t, err, gateway.CodeInvalidRequest)
		if n := h.Count(store.Transactions); n != 0 {
			t.Fatalf("%d payments stored", n)
		}
	})
}

func TestScenarioOnBehalf004MirrorLivesInTheTenantDatabase(t *testing.T) {
	conformance.Scenario(t, "S-BEHALF-004")
	for _, engine := range testdb.Engines {
		t.Run(engine, func(t *testing.T) {
			d := newDatabasePerTenant(t, engine, map[string]string{"EGYPAY_STORAGE": "scoped"}, true, true)
			central := d.e.Payments().Scope(egypay.ScopeCentral)
			reference := collectFor(t, d.ctx, central)
			theirs := central.Scope(egypay.TenantScope("acme"))
			if mirror := egypaytest.Must(theirs.FindOrFail(d.ctx, reference)).In(t); !mirror.IsMirror() {
				t.Fatalf("not a mirror: %+v", mirror)
			}
			response := central.HandleWebhook(d.ctx, "fake", fake.PaidWebhook(reference, gateway.EGPMoney(40000)))
			expectStatus(t, response.Status, 200, "central webhook")
			if p := egypaytest.Must(theirs.FindOrFail(d.ctx, reference)).In(t); p.Status != gateway.StatusPaid {
				t.Fatalf("mirror %s", p.Status)
			}
			// Two databases, one row each.
			if n := tableRows(t, d.ctx, d.acme, store.Transactions); n != 1 {
				t.Fatalf("acme's payment_transactions %d", n)
			}
			if n := tableRows(t, d.ctx, d.central, store.Transactions); n != 1 {
				t.Fatalf("central payment_transactions %d", n)
			}
			expectSightings(t, d.listener.of(reference))
		})
	}
}
