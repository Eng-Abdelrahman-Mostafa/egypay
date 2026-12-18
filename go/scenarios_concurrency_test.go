package egypay_test

import (
	"fmt"
	"sync"
	"testing"
	"time"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// paidTransitions counts the history rows that moved payment id to paid from another status.
func paidTransitions(t *testing.T, h *egypaytest.Harness, id int64) int {
	t.Helper()
	n, err := db.Table(store.Events).WhereEq("payment_transaction_id", id).WhereEq("to_status", "paid").
		WhereDistinctFrom("from_status", "paid").Count(h.DBContext())
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func statusChangedRows(t *testing.T, h *egypaytest.Harness, id int64) int {
	t.Helper()
	n, err := db.Table(store.Outbox).WhereEq("payment_transaction_id", id).WhereEq("kind", "status_changed").Count(h.DBContext())
	if err != nil {
		t.Fatal(err)
	}
	return n
}

// parallel runs n tasks at once and waits for them.
func parallel(n int, task func(i int)) {
	var start, done sync.WaitGroup
	start.Add(1)
	for i := range n {
		done.Add(1)
		go func() {
			defer done.Done()
			start.Wait()
			task(i)
		}()
	}
	start.Done()
	done.Wait()
}

func TestScenarioConcurrency001IdenticalWebhooksSettleOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := h.Checkout(12000).Payment
		webhook := fake.PaidWebhook(payment.Reference, gateway.EGPMoney(12000))
		codes := make([]int, 12)
		parallel(12, func(i int) { codes[i] = h.Post("/egypay/webhooks/fake", webhook).Code })
		for i, code := range codes {
			if code != 200 {
				t.Fatalf("delivery %d answered %d", i, code)
			}
		}
		if p := find(t, h, payment.Reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := paidTransitions(t, h, payment.ID); n != 1 {
			t.Fatalf("%d transitions to paid", n)
		}
		if n := statusChangedRows(t, h, payment.ID); n != 1 {
			t.Fatalf("%d status_changed rows", n)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if n := h.Count(store.Receipts); n != 1 {
			t.Fatalf("%d receipts", n)
		}
	})
}

func distinctPaidWebhook(reference string, minor int64, event string) *gateway.IncomingRequest {
	return fake.Webhook(fake.TestSecret, map[string]any{"event_id": event, "reference": reference,
		"transaction_id": "txn_" + reference, "status": "paid", "amount_minor": minor, "currency": "EGP"})
}

func TestScenarioConcurrency002DistinctEventsAndAnInquirySettleOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := h.Checkout(13000).Payment
		h.Fake.SetStatus(payment.Reference, gateway.StatusPaid)
		codes := make([]int, 12)
		var syncErr error
		parallel(13, func(i int) {
			if i == 12 {
				_, syncErr = h.Payments().Sync(h.Context, payment.Reference)
				return
			}
			codes[i] = h.Post("/egypay/webhooks/fake", distinctPaidWebhook(payment.Reference, 13000, fmt.Sprintf("evt_%d", i))).Code
		})
		if syncErr != nil {
			t.Fatalf("sync: %v", syncErr)
		}
		for i, code := range codes {
			if code != 200 {
				t.Fatalf("delivery %d answered %d", i, code)
			}
		}
		if p := find(t, h, payment.Reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := paidTransitions(t, h, payment.ID); n != 1 {
			t.Fatalf("%d transitions to paid", n)
		}
		if n := statusChangedRows(t, h, payment.ID); n != 1 {
			t.Fatalf("%d status_changed rows", n)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}

func TestScenarioConcurrency003OutOfOrderWebhooksNeverGoBackwards(t *testing.T) {
	conformance.Scenario(t, "S-CONC-003")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(14000).Payment.Reference
		for i, status := range []string{"paid", "pending", "failed"} {
			webhook := fake.Webhook(fake.TestSecret, map[string]any{"event_id": fmt.Sprintf("evt_order_%d", i),
				"reference": reference, "status": status, "amount_minor": 14000, "currency": "EGP"})
			expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, status)
		}
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := egypaytest.Count[egypay.PaymentStatusChanged](h.Events); n != 1 {
			t.Fatalf("PaymentStatusChanged %d", n)
		}
	})
}

func TestScenarioConcurrency004ForgedWebhooksAreNeverStored(t *testing.T) {
	conformance.Scenario(t, "S-CONC-004")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(15000).Payment.Reference
		payload := map[string]any{"event_id": "evt_forged", "reference": reference, "status": "paid", "amount_minor": 15000, "currency": "EGP"}
		other := map[string]any{"event_id": "evt_other", "reference": "pay_other", "status": "paid", "amount_minor": 1, "currency": "EGP"}
		body := gateway.MustJSON(payload)
		foreign := fake.Webhook(fake.TestSecret, other)
		borrowed := gateway.PostRequest(body).WithHeader("content-type", "application/json")
		signature, _ := foreign.Header(fake.SignatureHeader)
		borrowed = borrowed.WithHeader(fake.SignatureHeader, signature)
		requests := []*gateway.IncomingRequest{
			fake.Webhook("another-secret", payload),
			borrowed,
			gateway.PostRequest(body).WithHeader("content-type", "application/json"),
			gateway.PostRequest(body).WithHeader(fake.SignatureHeader, "zz"),
		}
		for i, r := range requests {
			expectStatus(t, h.Post("/egypay/webhooks/fake", r).Code, 401, fmt.Sprintf("forgery %d", i))
		}
		if n := h.Count(store.Receipts); n != 0 {
			t.Fatalf("%d receipts", n)
		}
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
		if n := egypaytest.Count[egypay.WebhookRejected](h.Events); n != 4 {
			t.Fatalf("WebhookRejected %d", n)
		}
		if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatal("PaymentSucceeded dispatched")
		}
	})
}

func TestScenarioConcurrency005WebhookForAnotherGatewaysPaymentIsIgnored(t *testing.T) {
	conformance.Scenario(t, "S-CONC-005")
	config := egypaytest.ConfigWith(map[string]string{"EGYPAY_DRIVERS": "backup", "EGYPAY_BACKUP_DRIVER": "fake", "EGYPAY_BACKUP_SECRET": fake.TestSecret})
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		reference := h.Checkout(16000).Payment.Reference
		expectStatus(t, h.Post("/egypay/webhooks/backup", fake.PaidWebhook(reference, gateway.EGPMoney(16000))).Code, 200, "backup")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioConcurrency007ParallelWebhooksAndInquiriesSettleOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-007")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := h.Checkout(50000).Payment
		h.Fake.SetStatus(payment.Reference, gateway.StatusPaid)
		identical := fake.PaidWebhook(payment.Reference, gateway.EGPMoney(50000))
		failures := make([]string, 16)
		parallel(16, func(i int) {
			switch i % 3 {
			case 0:
				if code := h.Post("/egypay/webhooks/fake", identical).Code; code != 200 {
					failures[i] = fmt.Sprintf("identical webhook answered %d", code)
				}
			case 1:
				if code := h.Post("/egypay/webhooks/fake", distinctPaidWebhook(payment.Reference, 50000, fmt.Sprintf("evt_race_%d", i))).Code; code != 200 {
					failures[i] = fmt.Sprintf("distinct webhook answered %d", code)
				}
			default:
				if _, err := h.Payments().Sync(h.Context, payment.Reference); err != nil {
					failures[i] = "inquiry: " + err.Error()
				}
			}
		})
		for _, f := range failures {
			if f != "" {
				t.Fatal(f)
			}
		}
		if p := find(t, h, payment.Reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := paidTransitions(t, h, payment.ID); n != 1 {
			t.Fatalf("%d transitions to paid", n)
		}
		if n := statusChangedRows(t, h, payment.ID); n != 1 {
			t.Fatalf("%d status_changed rows", n)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}

func TestScenarioConcurrency008ParallelRefundsNeverExceedThePayment(t *testing.T) {
	conformance.Scenario(t, "S-CONC-008")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := paidPayment(t, h, 10000)
		errs := make([]error, 16)
		parallel(16, func(i int) {
			_, errs[i] = h.Payments().Refund(h.Context, payment.Reference, refundOf(3000, fmt.Sprintf("race-%d", i)))
		})
		succeeded := 0
		for _, err := range errs {
			switch {
			case err == nil:
				succeeded++
			case egypaytest.Code(err) != string(gateway.CodeRefundExceedsPaid):
				t.Fatalf("unexpected refund error: %v", err)
			}
		}
		p := find(t, h, payment.Reference)
		if succeeded != 3 || p.Refunded.Minor != 9000 || p.Status != gateway.StatusPartiallyRefunded {
			t.Fatalf("%d succeeded, refunded %d, %s", succeeded, p.Refunded.Minor, p.Status)
		}
	})
}

// databaseFlow is S-DB-001's flow on one engine.
func databaseFlow(t *testing.T, h *egypaytest.Harness) {
	request := func() *gateway.CheckoutRequest {
		r := gateway.NewCheckoutRequest(gateway.EGPMoney(12000))
		r.IdempotencyKey = gateway.Ptr("pg-1")
		return r
	}
	first := egypaytest.Must(h.Payments().Checkout(h.Context, "", request())).In(t)
	second := egypaytest.Must(h.Payments().Checkout(h.Context, "", request())).In(t)
	if !second.Replayed || second.Payment.Reference != first.Payment.Reference {
		t.Fatal("the second checkout is not a replay")
	}
	reference := first.Payment.Reference
	webhook := fake.PaidWebhook(reference, gateway.EGPMoney(12000))
	expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "webhook")
	expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "webhook again")
	if p := find(t, h, reference); p.Status != gateway.StatusPaid {
		t.Fatalf("payment %s", p.Status)
	}
	egypaytest.Must(h.Payments().Refund(h.Context, reference, refundOf(10000, ""))).In(t)
	_, err := h.Payments().Refund(h.Context, reference, refundOf(2001, ""))
	expectCode(t, err, gateway.CodeRefundExceedsPaid)
	p := find(t, h, reference)
	if p.Status != gateway.StatusPartiallyRefunded || p.Refunded.Minor != 10000 {
		t.Fatalf("payment %s %d", p.Status, p.Refunded.Minor)
	}
	if history := egypaytest.Must(h.Payments().History(h.Context, reference)).In(t); len(history) != 3 {
		t.Fatalf("%d history rows", len(history))
	}
	h.Clock.Advance(30 * time.Minute)
	late := h.Checkout(500).Payment.Reference
	h.Fake.SetStatus(late, gateway.StatusExpired)
	h.Clock.Advance(30 * time.Minute)
	report := egypaytest.Must(h.Payments().Reconcile(h.Context, 15*time.Minute, 10)).In(t)
	if report.Checked != 1 || report.Changed != 1 {
		t.Fatalf("reconcile %+v", report)
	}
}

func TestScenarioDatabases001PostgreSQL(t *testing.T) {
	conformance.Scenario(t, "S-DB-001")
	databaseFlow(t, egypaytest.Fresh(t, "postgres", nil))
}

func TestScenarioDatabases002MySQL(t *testing.T) {
	conformance.Scenario(t, "S-DB-002")
	databaseFlow(t, egypaytest.Fresh(t, "mysql", nil))
}
