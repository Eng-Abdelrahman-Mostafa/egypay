package egypay_test

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

func expectCode(t *testing.T, err error, code gateway.Code) {
	t.Helper()
	if got := egypaytest.Code(err); got != string(code) {
		t.Fatalf("expected error %s, got %q (%v)", code, got, err)
	}
}

func refundOf(minor int64, reference string) *gateway.RefundRequest {
	r := gateway.NewRefundRequest(gateway.EGPMoney(minor))
	if reference != "" {
		r.RefundReference = reference
	}
	return r
}

// paidPayment is a checked out payment settled by an inquiry that reports paid.
func paidPayment(t *testing.T, h *egypaytest.Harness, minor int64) *store.PaymentTransaction {
	t.Helper()
	started := h.Checkout(minor)
	h.Fake.SetStatus(started.Payment.Reference, gateway.StatusPaid)
	payment := egypaytest.Must(h.Payments().Sync(h.Context, started.Payment.Reference)).In(t)
	if payment.Status != gateway.StatusPaid {
		t.Fatalf("payment is %s, want paid", payment.Status)
	}
	return payment
}

func find(t *testing.T, h *egypaytest.Harness, reference string) *store.PaymentTransaction {
	t.Helper()
	return egypaytest.Must(h.Payments().FindOrFail(h.Context, reference)).In(t)
}

func TestScenarioPayments001CheckoutStoresAPendingPayment(t *testing.T) {
	conformance.Scenario(t, "S-PAY-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		request := gateway.NewCheckoutRequest(gateway.EGPMoney(15000))
		request.Description = gateway.Ptr("Course")
		request.Metadata = map[string]any{"order_id": 42}
		started := egypaytest.Must(h.Payments().Checkout(h.Context, "fake", request)).In(t)
		if started.Replayed {
			t.Fatal("first checkout is a replay")
		}
		payment := started.Payment
		if payment.Status != gateway.StatusPending || !strings.HasPrefix(payment.Reference, "pay_") {
			t.Fatalf("payment %s %s", payment.Status, payment.Reference)
		}
		if payment.ProviderReference == nil || *payment.ProviderReference != "fake_"+payment.Reference {
			t.Fatalf("provider reference %v", payment.ProviderReference)
		}
		if n, ok := payment.Metadata["order_id"].(interface{ Int64() (int64, error) }); !ok {
			t.Fatalf("metadata %v", payment.Metadata)
		} else if v, _ := n.Int64(); v != 42 {
			t.Fatalf("order_id %v", v)
		}
		if link := started.Frontend()["link"]; link != "https://fake.egypay.test/checkout/"+payment.Reference {
			t.Fatalf("link %v", link)
		}
		sent := h.Fake.Checkouts()
		if len(sent) != 1 || *sent[0].WebhookURL != "https://shop.test/egypay/webhooks/fake" || *sent[0].ReturnURL != "https://shop.test/egypay/return/fake" {
			t.Fatalf("driver got %+v", sent)
		}
		found := find(t, h, payment.Reference)
		if found.Amount != gateway.EGPMoney(15000) {
			t.Fatalf("amount %v", found.Amount)
		}
		history := egypaytest.Must(h.Payments().History(h.Context, payment.Reference)).In(t)
		if len(history) != 1 || history[0].ToStatus != "pending" || history[0].Source != "checkout" {
			t.Fatalf("history %+v", history)
		}
		_, err := h.Payments().FindOrFail(h.Context, "pay_missing")
		expectCode(t, err, gateway.CodeNotFound)
	})
}

func TestScenarioPayments002IdempotencyKeys(t *testing.T) {
	conformance.Scenario(t, "S-PAY-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		checkout := func(minor int64, key string) (*egypay.StartedPayment, error) {
			request := gateway.NewCheckoutRequest(gateway.EGPMoney(minor))
			request.IdempotencyKey = gateway.Ptr(key)
			return h.Payments().Checkout(h.Context, "", request)
		}
		first := egypaytest.Must(checkout(9900, "order-1")).In(t)
		second := egypaytest.Must(checkout(9900, "order-1")).In(t)
		if !second.Replayed || second.Payment.Reference != first.Payment.Reference {
			t.Fatalf("second checkout is not a replay")
		}
		if l1, _ := first.Checkout.Link(); l1 != func() string { l, _ := second.Checkout.Link(); return l }() {
			t.Fatal("replay has another action")
		}
		if len(h.Fake.Checkouts()) != 1 {
			t.Fatalf("provider called %d times", len(h.Fake.Checkouts()))
		}
		_, err := checkout(10000, "order-1")
		expectCode(t, err, gateway.CodeIdempotencyConflict)
		if ge := gateway.AsError(err); ge.Message != "order-1" {
			t.Fatalf("conflict key %q", ge.Message)
		}

		h.Fake.FailNext(gateway.ErrProvider("fake", 422, "refused", "refused"))
		_, err = checkout(1000, "order-2")
		expectCode(t, err, gateway.CodeProvider)
		rows, _ := store.FindByIdempotencyKey(h.Egypay.Bind(h.Context), "", "order-2")
		if rows == nil || rows.Status != gateway.StatusFailed {
			t.Fatalf("row after refusal: %+v", rows)
		}
		retried := egypaytest.Must(checkout(1000, "order-2")).In(t)
		if retried.Replayed || retried.Payment.Status != gateway.StatusPending {
			t.Fatalf("retry %+v", retried)
		}

		h.Fake.FailNext(gateway.ErrProvider("fake", 502, "", "bad gateway"))
		_, err = checkout(1000, "order-3")
		expectCode(t, err, gateway.CodeProvider)
		row, _ := store.FindByIdempotencyKey(h.Egypay.Bind(h.Context), "", "order-3")
		if row == nil || row.Status != gateway.StatusPending {
			t.Fatalf("row after 502: %+v", row)
		}
		calls := len(h.Fake.Checkouts())
		_, err = checkout(1000, "order-3")
		expectCode(t, err, gateway.CodeInvalidState)
		if len(h.Fake.Checkouts()) != calls {
			t.Fatal("the provider was called again")
		}

		again := gateway.NewCheckoutRequest(gateway.EGPMoney(500))
		again.Reference = first.Payment.Reference
		_, err = h.Payments().Checkout(h.Context, "", again)
		expectCode(t, err, gateway.CodeInvalidRequest)
	})
}

func TestScenarioPayments003InquiriesSettleAndNeverGoBackwards(t *testing.T) {
	conformance.Scenario(t, "S-PAY-003")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		started := h.Checkout(5000)
		reference := started.Payment.Reference
		h.Fake.SetStatus(reference, gateway.StatusPaid)
		payment := egypaytest.Must(h.Payments().Sync(h.Context, reference)).In(t)
		if payment.Status != gateway.StatusPaid || payment.PaidAt == nil {
			t.Fatalf("payment %s paid_at %v", payment.Status, payment.PaidAt)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		changes := egypaytest.Of[egypay.PaymentStatusChanged](h.Events)
		if len(changes) != 1 || changes[0].From != gateway.StatusPending || changes[0].To != gateway.StatusPaid {
			t.Fatalf("changes %+v", changes)
		}
		h.Fake.SetStatus(reference, gateway.StatusFailed)
		payment = egypaytest.Must(h.Payments().Sync(h.Context, reference)).In(t)
		if payment.Status != gateway.StatusPaid {
			t.Fatalf("moved back to %s", payment.Status)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if history := egypaytest.Must(h.Payments().History(h.Context, reference)).In(t); len(history) != 2 {
			t.Fatalf("history %d rows", len(history))
		}
	})
}

func TestScenarioPayments004ADifferentAmountIsNeverSettled(t *testing.T) {
	conformance.Scenario(t, "S-PAY-004")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		started := h.Checkout(50000)
		reference := started.Payment.Reference
		h.Fake.SetStatus(reference, gateway.StatusPaid)
		h.Fake.SetAmount(reference, gateway.EGPMoney(100))
		payment := egypaytest.Must(h.Payments().Sync(h.Context, reference)).In(t)
		if payment.Status != gateway.StatusPending || payment.LastError == nil || !strings.Contains(*payment.LastError, "amount mismatch") {
			t.Fatalf("payment %s last_error %v", payment.Status, payment.LastError)
		}
		mismatches := egypaytest.Of[egypay.AmountMismatch](h.Events)
		if len(mismatches) != 1 || mismatches[0].Expected != gateway.EGPMoney(50000) || mismatches[0].Received == nil || *mismatches[0].Received != gateway.EGPMoney(100) {
			t.Fatalf("mismatches %+v", mismatches)
		}
		if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatal("PaymentSucceeded dispatched")
		}
		history := egypaytest.Must(h.Payments().History(h.Context, reference)).In(t)
		last := history[len(history)-1]
		if last.Note == nil || !strings.Contains(*last.Note, "amount mismatch") {
			t.Fatalf("last note %v", last.Note)
		}
	})
}

func TestScenarioPayments005Refunds(t *testing.T) {
	conformance.Scenario(t, "S-PAY-005")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := paidPayment(t, h, 10000)
		reference := payment.Reference
		payments := h.Payments()
		refund := egypaytest.Must(payments.Refund(h.Context, reference, refundOf(3000, "r-1"))).In(t)
		if refund.Status != "succeeded" {
			t.Fatalf("refund %s", refund.Status)
		}
		payment = find(t, h, reference)
		if payment.Status != gateway.StatusPartiallyRefunded || payment.Refunded.Minor != 3000 {
			t.Fatalf("payment %s refunded %d", payment.Status, payment.Refunded.Minor)
		}
		if r := h.Fake.Refunds(); len(r) != 1 || r[0].Amount.Minor != 3000 {
			t.Fatalf("provider refunds %+v", r)
		}
		again := egypaytest.Must(payments.Refund(h.Context, reference, refundOf(3000, "r-1"))).In(t)
		if again.ID != refund.ID || len(h.Fake.Refunds()) != 1 {
			t.Fatal("replayed refund called the provider or returned another row")
		}
		_, err := payments.Refund(h.Context, reference, refundOf(3100, "r-1"))
		expectCode(t, err, gateway.CodeIdempotencyConflict)
		_, err = payments.Refund(h.Context, reference, refundOf(7001, ""))
		expectCode(t, err, gateway.CodeRefundExceedsPaid)
		usd := gateway.NewRefundRequest(gateway.NewMoney(100, gateway.USD))
		_, err = payments.Refund(h.Context, reference, usd)
		expectCode(t, err, gateway.CodeInvalidRequest)

		egypaytest.Must(payments.Refund(h.Context, reference, refundOf(2000, ""))).In(t)
		payment = find(t, h, reference)
		if payment.Status != gateway.StatusPartiallyRefunded || payment.Refunded.Minor != 5000 {
			t.Fatalf("payment %s refunded %d", payment.Status, payment.Refunded.Minor)
		}
		egypaytest.Must(payments.Refund(h.Context, reference, refundOf(5000, ""))).In(t)
		payment = find(t, h, reference)
		if payment.Status != gateway.StatusRefunded || payment.Refundable().Minor != 0 {
			t.Fatalf("payment %s refundable %d", payment.Status, payment.Refundable().Minor)
		}
		if refunds := egypaytest.Must(payments.Refunds(h.Context, reference)).In(t); len(refunds) != 3 {
			t.Fatalf("%d refund rows", len(refunds))
		}
		if n := egypaytest.Count[egypay.PaymentRefunded](h.Events); n != 3 {
			t.Fatalf("PaymentRefunded %d", n)
		}
		_, err = payments.Refund(h.Context, reference, refundOf(1, ""))
		expectCode(t, err, gateway.CodeInvalidState)
	})
}

func TestScenarioPayments006RefusedRefundReleasesTheReservation(t *testing.T) {
	conformance.Scenario(t, "S-PAY-006")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := paidPayment(t, h, 10000)
		h.Fake.FailNext(gateway.ErrProvider("fake", 400, "refund_rejected", "rejected"))
		_, err := h.Payments().Refund(h.Context, payment.Reference, refundOf(10000, ""))
		expectCode(t, err, gateway.CodeProvider)
		refunds := egypaytest.Must(h.Payments().Refunds(h.Context, payment.Reference)).In(t)
		if len(refunds) != 1 || refunds[0].Status != "failed" {
			t.Fatalf("refunds %+v", refunds)
		}
		egypaytest.Must(h.Payments().Refund(h.Context, payment.Reference, refundOf(10000, ""))).In(t)
		if p := find(t, h, payment.Reference); p.Status != gateway.StatusRefunded {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioPayments007StatusMachineOperations(t *testing.T) {
	conformance.Scenario(t, "S-PAY-007")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payments := h.Payments()
		pending := h.Checkout(1000).Payment.Reference
		_, err := payments.Void(h.Context, pending)
		expectCode(t, err, gateway.CodeInvalidState)
		_, err = payments.Capture(h.Context, pending, nil)
		expectCode(t, err, gateway.CodeInvalidState)
		cancelled := egypaytest.Must(payments.Cancel(h.Context, pending)).In(t)
		if cancelled.Status != gateway.StatusCancelled || cancelled.CancelledAt == nil {
			t.Fatalf("cancel: %s %v", cancelled.Status, cancelled.CancelledAt)
		}

		authorized := h.Checkout(2000).Payment.Reference
		h.Fake.SetStatus(authorized, gateway.StatusAuthorized)
		egypaytest.Must(payments.Sync(h.Context, authorized)).In(t)
		captured := egypaytest.Must(payments.Capture(h.Context, authorized, nil)).In(t)
		if captured.Status != gateway.StatusPaid {
			t.Fatalf("captured %s", captured.Status)
		}
		voided := egypaytest.Must(payments.Void(h.Context, authorized)).In(t)
		if voided.Status != gateway.StatusVoided {
			t.Fatalf("voided %s", voided.Status)
		}
		if v := h.Fake.Voids(); len(v) != 1 || v[0] != authorized {
			t.Fatalf("voids %v", v)
		}

		manual := h.Checkout(3000).Payment.Reference
		marked := egypaytest.Must(payments.Mark(h.Context, manual, gateway.StatusPaid, "paid at the branch")).In(t)
		if marked.Status != gateway.StatusPaid {
			t.Fatalf("marked %s", marked.Status)
		}
		history := egypaytest.Must(payments.History(h.Context, manual)).In(t)
		last := history[len(history)-1]
		if last.Note == nil || *last.Note != "paid at the branch" || last.Source != "manual" {
			t.Fatalf("last history %+v", last)
		}
		_, err = payments.Mark(h.Context, manual, gateway.StatusPending, "back")
		expectCode(t, err, gateway.CodeInvalidState)
	})
}

func TestScenarioPayments008ReconcileStaleOpenPayments(t *testing.T) {
	conformance.Scenario(t, "S-PAY-008")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		first := h.Checkout(1000).Payment.Reference
		second := h.Checkout(2000).Payment.Reference
		h.Fake.SetStatus(first, gateway.StatusPaid)
		h.Fake.SetStatus(second, gateway.StatusExpired)
		report := egypaytest.Must(h.Payments().Reconcile(h.Context, 15*time.Minute, 100)).In(t)
		if report.Checked != 0 {
			t.Fatalf("checked %d right away", report.Checked)
		}
		h.Clock.Advance(20 * time.Minute)
		report = egypaytest.Must(h.Payments().Reconcile(h.Context, 15*time.Minute, 100)).In(t)
		if report.Checked != 2 || report.Changed != 2 {
			t.Fatalf("report %+v", report)
		}
		if find(t, h, first).Status != gateway.StatusPaid || find(t, h, second).Status != gateway.StatusExpired {
			t.Fatal("statuses after reconcile")
		}
	})
}

func TestScenarioPayments009AmbiguousRefundKeepsTheReservation(t *testing.T) {
	conformance.Scenario(t, "S-PAY-009")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := paidPayment(t, h, 10000)
		h.Fake.FailNext(gateway.ErrTimedOut("fake"))
		_, err := h.Payments().Refund(h.Context, payment.Reference, refundOf(10000, "r-timeout"))
		expectCode(t, err, gateway.CodeHTTP)
		refunds := egypaytest.Must(h.Payments().Refunds(h.Context, payment.Reference)).In(t)
		if len(refunds) != 1 || refunds[0].Status != "pending" {
			t.Fatalf("refunds %+v", refunds)
		}
		_, err = h.Payments().Refund(h.Context, payment.Reference, refundOf(100, ""))
		expectCode(t, err, gateway.CodeRefundExceedsPaid)
		refund := egypaytest.Must(h.Payments().CompleteRefund(h.Context, "r-timeout", gateway.OperationSucceeded, nil)).In(t)
		if refund.Status != "succeeded" {
			t.Fatalf("refund %s", refund.Status)
		}
		if p := find(t, h, payment.Reference); p.Status != gateway.StatusRefunded {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioPayments010RefundCountedOnce(t *testing.T) {
	conformance.Scenario(t, "S-PAY-010")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		payment := paidPayment(t, h, 10000)
		h.Fake.FailNext(gateway.ErrTimedOut("fake"))
		_, err := h.Payments().Refund(h.Context, payment.Reference, refundOf(3000, "r-late"))
		expectCode(t, err, gateway.CodeHTTP)
		// The provider did refund it.
		h.Fake.RecordRefund(payment.Reference, gateway.EGPMoney(3000))
		synced := egypaytest.Must(h.Payments().Sync(h.Context, payment.Reference)).In(t)
		if synced.Status != gateway.StatusPartiallyRefunded || synced.Refunded.Minor != 3000 {
			t.Fatalf("after inquiry %s %d", synced.Status, synced.Refunded.Minor)
		}
		egypaytest.Must(h.Payments().CompleteRefund(h.Context, "r-late", gateway.OperationSucceeded, nil)).In(t)
		p := find(t, h, payment.Reference)
		if p.Status != gateway.StatusPartiallyRefunded || p.Refunded.Minor != 3000 {
			t.Fatalf("after completion %s %d", p.Status, p.Refunded.Minor)
		}
	})
}

func TestScenarioPayments011NoProviderCallsInsideTransactions(t *testing.T) {
	conformance.Scenario(t, "S-PAY-011")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		err := store.Transaction(h.Egypay.Bind(h.Context), func(ctx context.Context) error {
			_, err := h.Payments().Checkout(ctx, "fake", gateway.NewCheckoutRequest(gateway.EGPMoney(10000)))
			return err
		})
		expectCode(t, err, gateway.CodeFramework)
		if len(h.Fake.Checkouts()) != 0 {
			t.Fatal("the provider received a request inside a transaction")
		}
		h.Checkout(10000)
		if len(h.Fake.Checkouts()) != 1 {
			t.Fatal("the provider did not receive the checkout")
		}
	})
}

func TestEventsWaitForTheCallersTransaction(t *testing.T) {
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		rolledBack := h.Checkout(1000).Payment.Reference
		ctx := h.Egypay.Bind(h.Context)
		err := store.Transaction(ctx, func(ctx context.Context) error {
			if _, err := h.Payments().Mark(ctx, rolledBack, gateway.StatusPaid, "at the branch"); err != nil {
				return err
			}
			if egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
				t.Error("an event left before the transaction committed")
			}
			return errors.New("roll back")
		})
		if err == nil || egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 0 {
			t.Fatalf("rolled back: %v, %d events", err, egypaytest.Count[egypay.PaymentSucceeded](h.Events))
		}
		if p := find(t, h, rolledBack); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s after the rollback", p.Status)
		}
		committed := h.Checkout(1000).Payment.Reference
		err = store.Transaction(ctx, func(ctx context.Context) error {
			_, err := h.Payments().Mark(ctx, committed, gateway.StatusPaid, "at the branch")
			return err
		})
		if err != nil || egypaytest.Count[egypay.PaymentSucceeded](h.Events) != 1 {
			t.Fatalf("committed: %v, %d events", err, egypaytest.Count[egypay.PaymentSucceeded](h.Events))
		}
		if rows := h.OutboxRows(); len(rows) != 1 || rows[0].Status != "delivered" {
			t.Fatalf("outbox %+v", rows)
		}
	})
}
