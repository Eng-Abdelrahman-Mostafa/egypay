package egypay_test

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
)

// syncWebhookQueue runs queued webhook processing at once, like Laravel's sync queue.
type syncWebhookQueue struct {
	e      *egypay.Egypay
	queued int
}

func (q *syncWebhookQueue) DispatchWebhook(ctx context.Context, job egypay.ProcessWebhook, _ string) error {
	q.queued++
	// A failing job leaves its receipt failed for the retry command, as a failed queued job does.
	_ = job.Run(ctx, q.e)
	return nil
}

func TestScenarioWebhooks005QueuedProcessingAndRetries(t *testing.T) {
	conformance.Scenario(t, "S-WH-005")
	config := egypaytest.ConfigWith(map[string]string{"EGYPAY_WEBHOOK_QUEUE": "true"})
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		queue := &syncWebhookQueue{e: h.Egypay}
		h.Egypay.SetQueue(queue)
		reference := h.Checkout(4000).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/fake", fake.PaidWebhook(reference, gateway.EGPMoney(4000))).Code, 200, "paid webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if queue.queued != 1 {
			t.Fatalf("%d jobs queued", queue.queued)
		}

		// A refund event needs an inquiry; the provider is down, so processing fails.
		h.Fake.FailNext(gateway.ErrHTTP("fake", "connection reset", false, true))
		refund := fake.Webhook(fake.TestSecret, map[string]any{"event_id": "r-down", "kind": "refund", "reference": reference, "status": "refunded"})
		h.Post("/egypay/webhooks/fake", refund)
		receipts := h.Receipts()
		if last := receipts[len(receipts)-1]; last.Status != "failed" || last.EventKey != "r-down" {
			t.Fatalf("receipt %s %s", last.EventKey, last.Status)
		}

		// The retry command picks it up once it's old enough.
		h.Clock.Advance(5 * time.Minute)
		output, err := h.Command("egypay:webhooks:retry --older-than 1")
		if err != nil {
			t.Fatalf("retry command failed: %v\n%s", err, output)
		}
		if !strings.Contains(output, "1 retried, 1 processed") {
			t.Fatalf("retry output %q", output)
		}
		receipts = h.Receipts()
		if last := receipts[len(receipts)-1]; last.Status != "processed" {
			t.Fatalf("receipt after retry %s", last.Status)
		}
	})
}

func TestScenarioWebhooks007StatusRoute(t *testing.T) {
	conformance.Scenario(t, "S-WH-007")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(7000).Payment.Reference
		response := h.Get("/egypay/transactions/" + reference)
		expectStatus(t, response.Code, 200, "status route")
		var body map[string]any
		if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
		if body["status"] != "pending" || body["amount"] != "70.00" || body["link"] != "https://fake.egypay.test/checkout/"+reference {
			t.Fatalf("body %v", body)
		}
		if got := response.Header().Get("Cache-Control"); got != "no-store" {
			t.Fatalf("cache-control %q", got)
		}
		expectStatus(t, h.Get("/egypay/transactions/pay_missing").Code, 404, "missing payment")
	})
	closed := egypaytest.ConfigWith(map[string]string{"EGYPAY_STATUS_ROUTE": "false"})
	egypaytest.Engines(t, closed, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(7000).Payment.Reference
		expectStatus(t, h.Get("/egypay/transactions/"+reference).Code, 404, "switched off")
	})
}

func TestScenarioWebhooks008TenantURLsWithoutTenancyAreNotFound(t *testing.T) {
	conformance.Scenario(t, "S-WH-008")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		if h.Egypay.Tenancy() != nil {
			t.Fatal("the harness has tenancy")
		}
		reference := h.Checkout(1000).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/fake/acme", fake.PaidWebhook(reference, gateway.EGPMoney(1000))).Code, 404, "tenant URL")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioWebhooks009DriversAndReconcileCommands(t *testing.T) {
	conformance.Scenario(t, "S-WH-009")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		output, err := h.Command("egypay:drivers")
		if err != nil || !strings.Contains(output, "fake") || !strings.Contains(output, "paymob") {
			t.Fatalf("egypay:drivers: %v\n%s", err, output)
		}
		reference := h.Checkout(8000).Payment.Reference
		h.Fake.SetStatus(reference, gateway.StatusPaid)
		h.Clock.Advance(30 * time.Minute)
		output, err = h.Command("egypay:reconcile")
		if err != nil || !strings.Contains(output, "1 checked, 1 changed") {
			t.Fatalf("egypay:reconcile: %v\n%s", err, output)
		}
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		output, err = h.Command("egypay:reconcile")
		if err != nil || !strings.Contains(output, "0 checked") {
			t.Fatalf("second egypay:reconcile: %v\n%s", err, output)
		}
	})
}

func TestScenarioConcurrency006SingleCallbackIdentifiesTheGatewayBySignature(t *testing.T) {
	conformance.Scenario(t, "S-CONC-006")
	config := egypaytest.ConfigWith(map[string]string{
		"EGYPAY_DRIVERS":           "backup",
		"EGYPAY_BACKUP_DRIVER":     "fake",
		"EGYPAY_BACKUP_SECRET":     "backup-secret",
		"EGYPAY_CALLBACK_GATEWAYS": "fake,backup",
	})
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		h.Egypay.Fake("backup")
		payments := h.Payments()
		started := egypaytest.Must(payments.Checkout(h.Context, "backup", gateway.NewCheckoutRequest(gateway.EGPMoney(17000)))).In(t)
		reference := started.Payment.Reference
		body := map[string]any{"reference": reference, "status": "paid", "amount_minor": 17000, "currency": "EGP"}

		// Signed with the primary's secret: it verifies as `fake`, which doesn't own the payment.
		expectStatus(t, payments.HandleAnyWebhook(h.Context, fake.Webhook(fake.TestSecret, body)).Status, 200, "fake's secret")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s after fake's webhook", p.Status)
		}
		expectStatus(t, payments.HandleAnyWebhook(h.Context, fake.Webhook("nobody", body)).Status, 401, "nobody's secret")
		expectStatus(t, payments.HandleAnyWebhook(h.Context, fake.Webhook("backup-secret", body)).Status, 200, "backup's secret")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s after backup's webhook", p.Status)
		}
	})
}
