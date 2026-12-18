package egypay_test

import (
	"errors"
	"testing"
	"time"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
)

// tenantData is a tenant's egypay data with its own fake secret.
func tenantData(secret string) map[string]any {
	return map[string]any{"default": "fake", "drivers": map[string]any{"fake": map[string]any{"secret": secret}}}
}

func TestScenarioTenancy001EachTenantIsVerifiedWithItsOwnSecret(t *testing.T) {
	conformance.Scenario(t, "S-TEN-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		tenants := egypay.StaticTenants{"acme": tenantData("acme-secret"), "globex": tenantData("globex-secret")}
		h.Egypay.SetTenancy(tenants)
		acme := egypay.WithTenant(h.Context, "acme")
		started := egypaytest.Must(h.Payments().Checkout(acme, "", gateway.NewCheckoutRequest(gateway.EGPMoney(9000)))).In(t)
		reference := started.Payment.Reference
		if started.Payment.TenantID != "acme" {
			t.Fatalf("tenant %q", started.Payment.TenantID)
		}
		if url := h.Payments().WebhookURL(acme, "fake"); url != "https://shop.test/egypay/webhooks/fake/acme" {
			t.Fatalf("webhook url %s", url)
		}
		payload := map[string]any{"event_id": "evt_" + reference + "_paid", "reference": reference,
			"transaction_id": "txn_" + reference, "status": "paid", "amount_minor": 9000, "currency": "EGP"}
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.Webhook(fake.TestSecret, payload)).Code, 401, "central secret to acme")
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.Webhook("globex-secret", payload)).Code, 401, "globex secret to acme")
		if n := egypaytest.Count[egypay.WebhookRejected](h.Events); n != 2 {
			t.Fatalf("WebhookRejected %d", n)
		}
		expectStatus(t, h.Post("/egypay/webhooks/fake/globex", fake.Webhook("globex-secret", payload)).Code, 200, "globex")
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.Webhook(fake.TestSecret, payload)).Code, 200, "central")
		if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatal("a tenant that does not own the payment settled it")
		}
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.Webhook("acme-secret", payload)).Code, 200, "acme")
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if p := egypaytest.Must(h.Payments().FindOrFail(acme, reference)).In(t); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if p, _ := h.Payments().Find(h.Context, reference); p != nil {
			t.Fatal("the central application sees acme's payment")
		}
		expectStatus(t, h.Post("/egypay/webhooks/fake/999999", fake.Webhook("acme-secret", payload)).Code, 404, "unknown tenant")
	})
}

func TestScenarioTenancy002NoFallbackToTheCentralAccount(t *testing.T) {
	conformance.Scenario(t, "S-TEN-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		tenants := egypay.StaticTenants{"bare": nil}
		h.Egypay.SetTenancy(tenants)
		driver := egypaytest.Must(h.Egypay.DriverFor(h.Context, "bare", "fake")).In(t)
		_, err := driver.Config().Secret("secret")
		expectCode(t, err, gateway.CodeNotConfigured)

		fallback := egypay.TenantCredentials{Tenants: tenants, Fallback: true}
		config := egypaytest.Must(fallback.Resolve(h.Context, "bare", "fake", h.Egypay.Config())).In(t)
		if secret, err := config.Secret("secret"); err != nil || secret != fake.TestSecret {
			t.Fatalf("fallback secret %q %v", secret, err)
		}

		bare := egypay.WithTenant(h.Context, "bare")
		h.Egypay.ResolveCredentialsWith(fallback)
		reference := egypaytest.Must(h.Payments().Checkout(bare, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(1000)))).In(t).Payment.Reference
		h.Egypay.ResolveCredentialsWith(egypay.TenantCredentials{Tenants: tenants})
		expectStatus(t, h.Post("/egypay/webhooks/fake/bare", fake.PaidWebhook(reference, gateway.EGPMoney(1000))).Code, 401, "central secret to the bare tenant")
	})
}

func TestScenarioOnBehalf003FailingListenerIsRetriedFromTheOutbox(t *testing.T) {
	conformance.Scenario(t, "S-BEHALF-003")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.SetTenancy(egypay.StaticTenants{"acme": nil})
		reference := h.Checkout(6000).Payment.Reference
		h.Fake.SetStatus(reference, gateway.StatusPaid)
		h.Events.FailOn(egypay.PaymentSucceeded{}, errors.New("listener down"))
		payment := egypaytest.Must(h.Payments().Sync(h.Context, reference)).In(t)
		if payment.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", payment.Status)
		}
		rows := h.OutboxRows()
		if len(rows) != 1 || rows[0].Status != "pending" || rows[0].LastError == nil {
			t.Fatalf("outbox %+v", rows)
		}
		if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatal("the failing listener recorded the event")
		}
		h.Events.FailOn(egypay.PaymentSucceeded{}, nil)
		tried, delivered, err := h.Payments().DeliverOutbox(h.Context, -time.Minute, 10)
		if err != nil || tried != 1 || delivered != 1 {
			t.Fatalf("deliver: %d tried, %d delivered, %v", tried, delivered, err)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if rows := h.OutboxRows(); rows[0].Status != "delivered" {
			t.Fatalf("outbox row %s", rows[0].Status)
		}
		tried, _, err = h.Payments().DeliverOutbox(h.Context, -time.Minute, 10)
		if err != nil || tried != 0 || egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 1 {
			t.Fatalf("second delivery tried %d (%v)", tried, err)
		}
	})
}
