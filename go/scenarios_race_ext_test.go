package egypay_test

import (
	"testing"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

const raceTasks = 16

// raceWebhooks delivers request to driver raceTasks times at once, one task in four running an
// inquiry instead; every delivery must answer 200.
func raceWebhooks(t *testing.T, h *egypaytest.Harness, driver string, request *gateway.IncomingRequest, reference string) {
	t.Helper()
	statuses := make([]int, raceTasks)
	parallel(raceTasks, func(i int) {
		if i%4 == 3 {
			// An inquiry racing the webhooks may fail on a transient lock; the webhooks must
			// still settle exactly once.
			_, _ = h.Payments().Sync(h.Context, reference)
			statuses[i] = 200
			return
		}
		statuses[i] = h.Payments().HandleWebhook(h.Context, driver, request).Status
	})
	for i, status := range statuses {
		if status != 200 {
			t.Fatalf("%s: delivery %d answered %d (all: %v)", driver, i, status, statuses)
		}
	}
}

// paidOnce checks reference is paid with one transition to paid and one status_changed row.
func paidOnce(t *testing.T, h *egypaytest.Harness, reference string) *store.PaymentTransaction {
	t.Helper()
	payment := find(t, h, reference)
	if payment.Status != gateway.StatusPaid {
		t.Fatalf("%s is %s", reference, payment.Status)
	}
	if n := paidTransitions(t, h, payment.ID); n != 1 {
		t.Fatalf("%d transitions to paid", n)
	}
	if n := statusChangedRows(t, h, payment.ID); n != 1 {
		t.Fatalf("%d status_changed rows", n)
	}
	return payment
}

func myFatoorahHarnesses(t *testing.T, fn func(t *testing.T, h *egypaytest.Harness)) {
	egypaytest.Engines(t, egypaytest.ConfigWith(egypaytest.TestEnv("myfatoorah", nil)), fn)
}

func TestScenarioConcurrency010ParallelMyFatoorahWebhooksSettleOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-010")
	myFatoorahHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider("myfatoorah"))
		request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
		request.Reference = pipelineReference
		reference := egypaytest.Must(h.Payments().Checkout(h.Context, "myfatoorah", request)).In(t).Payment.Reference
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("myfatoorah"), egypaytest.Fixture("myfatoorah/webhook_paid.json"))).In(t)
		raceWebhooks(t, h, "myfatoorah", webhook, reference)
		paidOnce(t, h, reference)
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}

// myFatoorahRefundStatus answers MyFatoorah's API from its fixtures, with the refund-status
// endpoint answering refundStatus.
func myFatoorahRefundStatus(t testing.TB, refundStatus string) *egypaytest.Provider {
	return providerWith(t, "myfatoorah", [][2]string{{"*/v2/GetRefundStatus", refundStatus}}, nil)
}

func TestScenarioConcurrency012ParallelMyFatoorahRefundWebhooksCountOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-012")
	myFatoorahHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		base := h.Context
		config := egypaytest.TestConfig("myfatoorah")
		h.Context = gateway.WithTransport(base, myFatoorahRefundStatus(t, `{"IsSuccess": true, "Data": {"RefundStatusResult": []}}`))
		request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
		request.Reference = pipelineReference
		egypaytest.Must(h.Payments().Checkout(h.Context, "myfatoorah", request)).In(t)
		paid := egypaytest.Must(egypaytest.SignedWebhook(config, egypaytest.Fixture("myfatoorah/webhook_paid.json"))).In(t)
		expectStatus(t, h.Payments().HandleWebhook(h.Context, "myfatoorah", paid).Status, 200, "paid webhook")
		// MyFatoorah takes the refund for review.
		refund := egypaytest.Must(h.Payments().Refund(h.Context, pipelineReference, refundOf(2500, "rf_mf"))).In(t)
		if refund.Status != "pending" {
			t.Fatalf("refund %s", refund.Status)
		}

		// Approved: the signed refund webhook, delivered many times at once, and the refund
		// status now listing it.
		h.Context = gateway.WithTransport(base, myFatoorahRefundStatus(t, `{"IsSuccess": true, "Data": {"RefundStatusResult": [
			{"RefundId": 309963, "RefundStatus": "Refunded", "RefundAmount": 25, "BaseCurrency": "EGP"}]}}`))
		webhook := egypaytest.Must(egypaytest.SignedWebhook(config, egypaytest.Fixture("myfatoorah/webhook_refund.json"))).In(t)
		raceWebhooks(t, h, "myfatoorah", webhook, pipelineReference)
		payment := find(t, h, pipelineReference)
		if payment.Status != gateway.StatusPartiallyRefunded || payment.Refunded.Minor != 2500 {
			t.Fatalf("payment %s refunded %d", payment.Status, payment.Refunded.Minor)
		}
		n, err := db.Table(store.Events).WhereEq("payment_transaction_id", payment.ID).
			WhereEq("to_status", "partially_refunded").Count(h.DBContext())
		if err != nil || n != 1 {
			t.Fatalf("%d transitions to partially_refunded (%v)", n, err)
		}

		// The application records its own refund's outcome: the total stays 2500, not 5000.
		providerID := "309963"
		egypaytest.Must(h.Payments().CompleteRefund(h.Context, "rf_mf", gateway.OperationSucceeded, &providerID)).In(t)
		payment = find(t, h, pipelineReference)
		if payment.Refunded.Minor != 2500 || payment.Refundable().Minor != 7500 {
			t.Fatalf("refunded %d, refundable %d", payment.Refunded.Minor, payment.Refundable().Minor)
		}
		_, err = h.Payments().Refund(h.Context, pipelineReference, refundOf(7501, ""))
		expectCode(t, err, gateway.CodeRefundExceedsPaid)
	})
}
