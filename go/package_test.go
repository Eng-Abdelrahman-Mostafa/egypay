package egypay_test

import (
	"context"
	"sync/atomic"
	"testing"

	laravel "go.laravel.com"
	"go.laravel.com/db"
	"go.laravel.com/db/sqlite"
	"go.laravel.com/laraveltest"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

func newApp(t testing.TB, pkg *egypay.Package, with ...laraveltest.Option) *laraveltest.Client {
	t.Helper()
	env := egypaytest.Env()
	env["DATABASE_URL"] = "sqlite::memory:"
	env["QUEUE_CONNECTION"] = "sync"
	with = append([]laraveltest.Option{laraveltest.Env(env), laraveltest.RefreshDatabase}, with...)
	if pkg == nil {
		pkg = &egypay.Package{}
	}
	return laraveltest.New(t, laravel.Options{
		Drivers:  []db.Driver{sqlite.Driver},
		Packages: []laravel.Package{pkg},
	}, with...)
}

// succeeded counts the PaymentSucceeded events the application's listener received.
var succeeded atomic.Int64

func countSuccess(_ context.Context, _ egypay.PaymentSucceeded) error {
	succeeded.Add(1)
	return nil
}

func withSuccessListener() laraveltest.Option {
	return laraveltest.OptionFunc(func(_ testing.TB, options *laravel.Options) {
		options.Listeners = append(options.Listeners, laravel.Listen(countSuccess))
	})
}

func postSigned(client *laraveltest.Client, path string, webhook *gateway.IncomingRequest) {
	signature, _ := webhook.Header(fake.SignatureHeader)
	client.WithHeader(fake.SignatureHeader, signature).PostBody(path, "application/json", webhook.Body).AssertOK()
}

func TestThePackageRunsTenantsReturnsListenersAndTheQueue(t *testing.T) {
	succeeded.Store(0)
	tenants := egypay.StaticTenants{"acme": tenantData("acme-secret")}
	client := newApp(t, &egypay.Package{Tenancy: tenants}, withSuccessListener(),
		laraveltest.Env(map[string]string{"EGYPAY_WEBHOOK_QUEUE": "true"}))
	ctx := client.Context()
	e := egypay.From(ctx)
	provider := e.Fake("fake")
	if !e.Config().Webhook.Queue {
		t.Fatal("EGYPAY_WEBHOOK_QUEUE was not read")
	}

	// A tenant's webhook on the raw route with the optional tenant segment, processed through
	// the (sync) queue, reaching the application's listener.
	acme := egypay.WithTenant(ctx, "acme")
	started, err := e.Payments().Checkout(acme, "", gateway.NewCheckoutRequest(gateway.EGPMoney(4100)))
	if err != nil {
		t.Fatal(err)
	}
	reference := started.Payment.Reference
	payload := map[string]any{"event_id": "evt_" + reference, "reference": reference, "status": "paid", "amount_minor": 4100, "currency": "EGP"}
	postSigned(client, "/egypay/webhooks/fake/acme", fake.Webhook("acme-secret", payload))
	payment, err := e.Payments().FindOrFail(acme, reference)
	if err != nil || payment.Status != gateway.StatusPaid {
		t.Fatalf("tenant payment %v %v", payment, err)
	}
	if n := succeeded.Load(); n != 1 {
		t.Fatalf("the listener received %d PaymentSucceeded", n)
	}
	client.PostBody("/egypay/webhooks/fake/nobody", "application/json", []byte("{}")).AssertNotFound()

	// The return page inquires and redirects.
	central, err := e.Payments().Checkout(ctx, "", gateway.NewCheckoutRequest(gateway.EGPMoney(900)))
	if err != nil {
		t.Fatal(err)
	}
	provider.SetStatus(central.Payment.Reference, gateway.StatusPaid)
	client.WithoutRedirects().Get("/egypay/return/fake?reference="+central.Payment.Reference).
		AssertStatus(303).AssertHeader("Location", "/paid?reference="+central.Payment.Reference+"&status=paid")
	if n := succeeded.Load(); n != 2 {
		t.Fatalf("the listener received %d PaymentSucceeded", n)
	}
}

func TestThePackageInstallsRoutesCommandsAndMigrations(t *testing.T) {
	client := newApp(t, nil)
	ctx := client.Context()
	e := egypay.From(ctx)
	e.Fake("fake")
	started, err := e.Payments().Checkout(ctx, "", gateway.NewCheckoutRequest(gateway.EGPMoney(7000)))
	if err != nil {
		t.Fatal(err)
	}
	reference := started.Payment.Reference
	if started.Checkout.Provider != "fake" {
		t.Fatalf("provider %s", started.Checkout.Provider)
	}
	webhook := fake.PaidWebhook(reference, gateway.EGPMoney(7000))
	signature, _ := webhook.Header(fake.SignatureHeader)
	client.WithHeader(fake.SignatureHeader, signature).
		PostBody("/egypay/webhooks/fake", "application/json", webhook.Body).AssertOK()
	payment, err := e.Payments().FindOrFail(ctx, reference)
	if err != nil || payment.Status != gateway.StatusPaid {
		t.Fatalf("payment %v %v", payment, err)
	}
	client.GetJSON("/egypay/transactions/" + reference).AssertOK()
	client.AssertDatabaseCount("payment_webhook_receipts", 1)
	client.Command("egypay:drivers").AssertSuccessful().AssertOutputContains("fake")
	client.Command("egypay:reconcile --older-than 1").AssertSuccessful().AssertOutputContains("central: 0 checked")
	client.Command("egypay:outbox").AssertSuccessful().AssertOutputContains("central: 0 pending")
	client.Command("egypay:webhooks:retry").AssertSuccessful().AssertOutputContains("central: 0 retried")
}
