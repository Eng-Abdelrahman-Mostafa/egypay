package egypay_test

import (
	"log/slog"
	"net/http"
	"testing"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

func expectStatus(t *testing.T, got, want int, what string) {
	t.Helper()
	if got != want {
		t.Fatalf("%s: status %d, want %d", what, got, want)
	}
}

func TestScenarioWebhooks001SignedWebhookSettlesOnce(t *testing.T) {
	conformance.Scenario(t, "S-WH-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(25000).Payment.Reference
		webhook := fake.PaidWebhook(reference, gateway.EGPMoney(25000))
		expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "first webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "replay")
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d after replay", n)
		}
		duplicate := false
		for _, e := range egypaytest.Of[egypay.WebhookReceived](h.Events) {
			duplicate = duplicate || e.Duplicate
		}
		if !duplicate {
			t.Fatal("no duplicate WebhookReceived")
		}
		receipts := h.Receipts()
		if len(receipts) != 1 || receipts[0].Status != "processed" || receipts[0].Attempts != 1 {
			t.Fatalf("receipts %+v", receipts)
		}
		expectStatus(t, h.Send(http.MethodGet, "/egypay/webhooks/fake", webhook).Code, 200, "GET webhook")
	})
}

func TestScenarioWebhooks002ForgedWebhooksAreRefused(t *testing.T) {
	conformance.Scenario(t, "S-WH-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(10000).Payment.Reference
		payload := map[string]any{"event_id": "evt_" + reference + "_paid", "reference": reference,
			"transaction_id": "txn_" + reference, "status": "paid", "amount_minor": 10000, "currency": "EGP"}
		unsigned := gateway.PostRequest(gateway.MustJSON(payload)).WithHeader("content-type", "application/json")
		expectStatus(t, h.Post("/egypay/webhooks/fake", unsigned).Code, 401, "unsigned")
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.Webhook("another-secret", payload)).Code, 401, "other secret")
		tampered := fake.Webhook(fake.TestSecret, payload)
		payload["amount_minor"] = 1
		tampered.Body = gateway.MustJSON(payload)
		expectStatus(t, h.Post("/egypay/webhooks/fake", tampered).Code, 401, "tampered")
		valid := fake.PaidWebhook(reference, gateway.EGPMoney(10000))
		expectStatus(t, h.Post("/egypay/webhooks/nope", valid).Code, 404, "unknown driver")
		expectStatus(t, h.Post("/egypay/webhooks/paymob", valid).Code, 401, "unconfigured driver")

		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
		if n := h.Count(store.Receipts); n != 0 {
			t.Fatalf("%d receipts", n)
		}
		rejected := egypaytest.Of[egypay.WebhookRejected](h.Events)
		if len(rejected) != 5 {
			t.Fatalf("WebhookRejected %d", len(rejected))
		}
		invalid := false
		for _, r := range rejected {
			invalid = invalid || (r.Reason == "invalid signature" && r.Status == 401)
		}
		if !invalid {
			t.Fatalf("no invalid-signature rejection: %+v", rejected)
		}
		if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatal("PaymentSucceeded dispatched")
		}
	})
}

func TestScenarioWebhooks003AmountsMustMatch(t *testing.T) {
	conformance.Scenario(t, "S-WH-003")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(30000).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.PaidWebhook(reference, gateway.EGPMoney(300))).Code, 200, "short amount")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
		if n := egypaytest.Count[egypay.AmountMismatch](h.Events); n != 1 {
			t.Fatalf("AmountMismatch %d", n)
		}
		noAmount := fake.Webhook(fake.TestSecret, map[string]any{"event_id": "evt_no_amount", "reference": reference, "status": "paid"})
		expectStatus(t, h.Post("/egypay/webhooks/fake", noAmount).Code, 200, "no amount")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
		mismatches := egypaytest.Of[egypay.AmountMismatch](h.Events)
		if len(mismatches) != 2 || mismatches[1].Received != nil {
			t.Fatalf("mismatches %+v", mismatches)
		}
		unknown := fake.PaidWebhook("pay_unknown", gateway.EGPMoney(100))
		expectStatus(t, h.Post("/egypay/webhooks/fake", unknown).Code, 200, "unknown payment")
		ignored := false
		for _, r := range h.Receipts() {
			ignored = ignored || (r.Status == "ignored" && r.EventKey == "evt_pay_unknown_paid")
		}
		if !ignored {
			t.Fatalf("receipts %+v", h.Receipts())
		}
	})
}

func TestScenarioWebhooks004RefundWebhooksTakeTheProviderTotal(t *testing.T) {
	conformance.Scenario(t, "S-WH-004")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(10000).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.PaidWebhook(reference, gateway.EGPMoney(10000))).Code, 200, "paid")
		egypaytest.Must(h.Payments().Refund(h.Context, reference, refundOf(3000, ""))).In(t)
		refund := fake.Webhook(fake.TestSecret, map[string]any{"event_id": "r1", "kind": "refund", "reference": reference,
			"status": "refunded", "amount_minor": 3000, "currency": "EGP"})
		expectStatus(t, h.Post("/egypay/webhooks/fake", refund).Code, 200, "refund webhook")
		p := find(t, h, reference)
		if p.Status != gateway.StatusPartiallyRefunded || p.Refunded.Minor != 3000 {
			t.Fatalf("payment %s %d", p.Status, p.Refunded.Minor)
		}
		if n := egypaytest.Count[egypay.PaymentRefunded](h.Events); n != 1 {
			t.Fatalf("PaymentRefunded %d", n)
		}
	})
}

func TestScenarioWebhooks006ReturnRouteInquires(t *testing.T) {
	conformance.Scenario(t, "S-WH-006")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(6000).Payment.Reference
		url := "/egypay/return/fake?reference=" + reference + "&status=paid"
		response := h.Get(url)
		expectStatus(t, response.Code, 303, "pending return")
		if got := response.Header().Get("Location"); got != "/pending?reference="+reference+"&status=pending" {
			t.Fatalf("location %s", got)
		}
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
		if n := len(h.Fake.Inquiries()); n != 1 {
			t.Fatalf("%d inquiries", n)
		}
		h.Fake.SetStatus(reference, gateway.StatusPaid)
		response = h.Get(url)
		if got := response.Header().Get("Location"); got != "/paid?reference="+reference+"&status=paid" {
			t.Fatalf("location %s", got)
		}
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		failed := h.Checkout(6000).Payment.Reference
		h.Fake.SetStatus(failed, gateway.StatusFailed)
		if got := h.Get("/egypay/return/fake?reference=" + failed).Header().Get("Location"); got != "/failed?reference="+failed+"&status=failed" {
			t.Fatalf("location %s", got)
		}
		if got := h.Get("/egypay/return/fake?reference=pay_nope").Header().Get("Location"); got != "/pending?status=unknown" {
			t.Fatalf("location %s", got)
		}
	})
}

// routingEnv is the routing area setup: fake (default), backup and spare, all on the fake
// driver with the test secret, routed in that order.
func routingEnv() map[string]string {
	return mergeEnv(egypaytest.Env(), map[string]string{
		"EGYPAY_DRIVERS":       "backup,spare",
		"EGYPAY_BACKUP_DRIVER": "fake",
		"EGYPAY_BACKUP_SECRET": fake.TestSecret,
		"EGYPAY_BACKUP_LABEL":  "Backup cards",
		"EGYPAY_BACKUP_LOGO":   "backup",
		"EGYPAY_SPARE_DRIVER":  "fake",
		"EGYPAY_SPARE_SECRET":  fake.TestSecret,
		"EGYPAY_ROUTE":         "fake,backup,spare",
	})
}

func mergeEnv(base, extra map[string]string) map[string]string {
	out := map[string]string{}
	for k, v := range base {
		out[k] = v
	}
	for k, v := range extra {
		out[k] = v
	}
	return out
}

func routingArea() *egypay.Config { return egypay.FromEnv(egypay.MapEnv(routingEnv())) }

func TestScenarioRouting007DisabledGatewayStillSettles(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-007")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.Fake("backup")
		started := egypaytest.Must(h.Payments().Checkout(h.Context, "backup", gateway.NewCheckoutRequest(gateway.EGPMoney(4000)))).In(t)

		// The application restarts with EGYPAY_BACKUP_ENABLED=false, on the same database.
		disabledConfig := egypay.FromEnv(egypay.MapEnv(mergeEnv(routingEnv(), map[string]string{"EGYPAY_BACKUP_ENABLED": "false"})))
		h.Egypay = egypay.New(disabledConfig).SetDatabase(h.DB).SetEvents(h.Events).SetLogger(slog.New(slog.DiscardHandler))
		h.Egypay.Fake("backup")
		_, err := h.Payments().Checkout(h.Context, "backup", gateway.NewCheckoutRequest(gateway.EGPMoney(4000)))
		expectCode(t, err, gateway.CodeUnavailable)
		expectStatus(t, h.Post("/egypay/webhooks/backup", fake.PaidWebhook(started.Payment.Reference, gateway.EGPMoney(4000))).Code, 200, "webhook")
		if p := find(t, h, started.Payment.Reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioRouting011PaymentAfterFailureNeedsReview(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-011")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(2500).Payment.Reference
		h.Fake.SetStatus(reference, gateway.StatusExpired)
		egypaytest.Must(h.Payments().Sync(h.Context, reference)).In(t)
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.PaidWebhook(reference, gateway.EGPMoney(2500))).Code, 200, "webhook")
		p := find(t, h, reference)
		if p.Status != gateway.StatusPaid || !p.NeedsReview {
			t.Fatalf("payment %s review %v", p.Status, p.NeedsReview)
		}
		if n := egypaytest.Count[egypay.PaymentNeedsReview](h.Events); n != 1 {
			t.Fatalf("PaymentNeedsReview %d", n)
		}
	})
}
