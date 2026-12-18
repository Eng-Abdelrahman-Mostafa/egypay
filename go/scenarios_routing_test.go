package egypay_test

import (
	"strings"
	"testing"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fees"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
)

// routingWith is the routing area setup with extra variables.
func routingWith(extra map[string]string) func() *egypay.Config {
	return func() *egypay.Config { return egypay.FromEnv(egypay.MapEnv(mergeEnv(routingEnv(), extra))) }
}

// routingFakes are the area's three gateways' provider sides.
func routingFakes(h *egypaytest.Harness) (*fake.Gateway, *fake.Gateway, *fake.Gateway) {
	h.Fake = h.Egypay.Fake("fake")
	return h.Fake, h.Egypay.Fake("backup"), h.Egypay.Fake("spare")
}

func egpOrder(minor int64) *gateway.CheckoutRequest {
	return gateway.NewCheckoutRequest(gateway.EGPMoney(minor))
}

func keyed(request *gateway.CheckoutRequest, key string) *gateway.CheckoutRequest {
	request.IdempotencyKey = &key
	return request
}

func checkouts(t *testing.T, g *fake.Gateway, want int, what string) {
	t.Helper()
	if n := len(g.Checkouts()); n != want {
		t.Fatalf("%s: %d checkout calls, want %d", what, n, want)
	}
}

func TestScenarioRouting001PrimaryTakesThePayment(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-001")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, _ := routingFakes(h)
		started := egypaytest.Must(h.Payments().CheckoutRouted(h.Context, egpOrder(10000), nil)).In(t)
		if started.Payment.Provider != "fake" || len(started.Skipped) != 0 || started.Intent == nil {
			t.Fatalf("provider %s, skipped %v, intent %v", started.Payment.Provider, started.Skipped, started.Intent)
		}
		checkouts(t, primary, 1, "fake")
		checkouts(t, backup, 0, "backup")
	})
}

func TestScenarioRouting002RefusedConnectionFailsOver(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-002")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, spare := routingFakes(h)
		primary.FailCheckouts(gateway.ErrConnectionRefused("fake"))
		payments := h.Payments()
		started := egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(10000), nil)).In(t)
		if started.Payment.Provider != "backup" {
			t.Fatalf("provider %s", started.Payment.Provider)
		}
		if len(started.Skipped) != 1 || started.Skipped[0].Gateway != "fake" || started.Skipped[0].Reference == nil {
			t.Fatalf("skipped %+v", started.Skipped)
		}
		// The refused attempt is stored as failed: the provider never saw it.
		if p := find(t, h, *started.Skipped[0].Reference); p.Status != gateway.StatusFailed {
			t.Fatalf("refused attempt %s", p.Status)
		}
		checkouts(t, backup, 1, "backup")
		checkouts(t, spare, 0, "spare")
		attempts := egypaytest.Must(payments.Attempts(h.Context, started.Intent.Reference)).In(t)
		if len(attempts) != 2 {
			t.Fatalf("%d attempts", len(attempts))
		}
	})
}

func TestScenarioRouting003OnlyCertainRefusalsFailOver(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-003")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, _ := routingFakes(h)
		payments := h.Payments()

		// A 4xx refusal proves the provider holds nothing.
		primary.FailCheckouts(gateway.ErrProvider("fake", 422, "", "merchant disabled"))
		started := egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(5000), nil)).In(t)
		if started.Payment.Provider != "backup" {
			t.Fatalf("provider %s", started.Payment.Provider)
		}

		// A timeout may hide a payment the provider created: routing stops.
		primary.FailCheckouts(gateway.ErrTimedOut("fake"))
		_, err := payments.CheckoutRouted(h.Context, egpOrder(6000), nil)
		expectCode(t, err, gateway.CodeHTTP)
		if ge := gateway.AsError(err); ge == nil || !ge.Timeout {
			t.Fatalf("expected a timeout, got %v", err)
		}
		checkouts(t, backup, 1, "backup after a timeout")

		// So does a server error.
		primary.FailCheckouts(gateway.ErrProvider("fake", 503, "", "unavailable"))
		_, err = payments.CheckoutRouted(h.Context, egpOrder(7000), nil)
		expectCode(t, err, gateway.CodeProvider)
		checkouts(t, backup, 1, "backup after a 503")
	})
}

func TestScenarioRouting004RetryAfterUnknownOutcome(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-004")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, _ := routingFakes(h)
		primary.FailCheckouts(gateway.ErrTimedOut("fake"))
		payments := h.Payments()
		request := func() *gateway.CheckoutRequest { return keyed(egpOrder(8000), "order-80") }
		if _, err := payments.CheckoutRouted(h.Context, request(), nil); err == nil {
			t.Fatal("the timed-out checkout succeeded")
		}
		primary.ClearCheckoutFailures()

		// Same key again: the first attempt may still be paid at the provider.
		_, err := payments.CheckoutRouted(h.Context, request(), nil)
		expectCode(t, err, gateway.CodeInvalidState)
		checkouts(t, backup, 0, "backup")
		checkouts(t, primary, 0, "fake")

		// Once reconciliation learns the provider never took it, a new attempt may start.
		intent := egypaytest.Must(payments.CreateIntent(h.Context, request())).In(t)
		attempts := egypaytest.Must(payments.Attempts(h.Context, intent.Reference)).In(t)
		stuck := attempts[0].Reference
		primary.SetStatus(stuck, gateway.StatusFailed)
		egypaytest.Must(payments.Sync(h.Context, stuck)).In(t)
		retried := egypaytest.Must(payments.CheckoutRouted(h.Context, request(), nil)).In(t)
		if retried.Replayed || retried.Payment.Provider != "fake" {
			t.Fatalf("replayed %v, provider %s", retried.Replayed, retried.Payment.Provider)
		}
	})
}

func TestScenarioRouting005RepeatedRoutedCheckoutReturnsTheOpenAttempt(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-005")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		primary, _, _ := routingFakes(h)
		payments := h.Payments()
		first := egypaytest.Must(payments.CheckoutRouted(h.Context, keyed(egpOrder(9000), "order-90"), nil)).In(t)
		again := egypaytest.Must(payments.CheckoutRouted(h.Context, keyed(egpOrder(9000), "order-90"), nil)).In(t)
		if !again.Replayed || again.Payment.Reference != first.Payment.Reference {
			t.Fatalf("replayed %v, %s vs %s", again.Replayed, again.Payment.Reference, first.Payment.Reference)
		}
		checkouts(t, primary, 1, "fake")
		_, err := payments.CheckoutRouted(h.Context, keyed(egpOrder(9100), "order-90"), nil)
		expectCode(t, err, gateway.CodeIdempotencyConflict)
	})
}

func TestScenarioRouting006UnavailableGatewaysAreSkipped(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-006")
	config := routingWith(map[string]string{"EGYPAY_FAKE_ENABLED": "false", "EGYPAY_BACKUP_MAX_MINOR": "10000"})
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, spare := routingFakes(h)
		payments := h.Payments()
		started := egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(15000), nil)).In(t)
		if started.Payment.Provider != "spare" {
			t.Fatalf("provider %s", started.Payment.Provider)
		}
		if len(started.Skipped) != 2 || started.Skipped[0].Gateway != "fake" || started.Skipped[1].Gateway != "backup" {
			t.Fatalf("skipped %+v", started.Skipped)
		}
		checkouts(t, primary, 0, "fake")
		checkouts(t, backup, 0, "backup")
		checkouts(t, spare, 1, "spare")

		_, err := payments.Checkout(h.Context, "fake", egpOrder(1000))
		expectCode(t, err, gateway.CodeUnavailable)

		// An explicit route wins over the configured one.
		route := routing.NewRoute("backup")
		started = egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(2000), &route)).In(t)
		if started.Payment.Provider != "backup" {
			t.Fatalf("explicit route: provider %s", started.Payment.Provider)
		}
	})
}

func TestScenarioRouting008CircuitOpensAndRoutingMovesOn(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-008")
	egypaytest.Engines(t, routingWith(map[string]string{"EGYPAY_CIRCUIT_THRESHOLD": "2"}), func(t *testing.T, h *egypaytest.Harness) {
		primary, backup, _ := routingFakes(h)
		primary.FailCheckouts(gateway.ErrConnectionRefused("fake"))
		payments := h.Payments()
		for i := range 2 {
			started := egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(1000), nil)).In(t)
			if len(started.Skipped) == 0 || started.Skipped[0].Reference == nil {
				t.Fatalf("checkout %d: skipped %+v", i+1, started.Skipped)
			}
		}
		// Open: the primary isn't tried at all now (no attempt is stored for it).
		started := egypaytest.Must(payments.CheckoutRouted(h.Context, egpOrder(1000), nil)).In(t)
		if started.Payment.Provider != "backup" {
			t.Fatalf("provider %s", started.Payment.Provider)
		}
		if !strings.Contains(started.Skipped[0].Reason, "circuit") || started.Skipped[0].Reference != nil {
			t.Fatalf("skipped %+v", started.Skipped[0])
		}
		checkouts(t, backup, 3, "backup")
	})
}

func TestScenarioRouting009PickerListsGatewaysAndMethods(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-009")
	egypaytest.Engines(t, routingWith(map[string]string{"EGYPAY_SPARE_ENABLED": "false"}), func(t *testing.T, h *egypaytest.Harness) {
		routingFakes(h)
		h.Egypay.SetFees(fees.NewSchedule().
			Surcharge(fees.Fixed(500).ForProvider("backup").ForMethod("card")).
			Gateway(fees.PercentBps(200).Named("card processing")))
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, egpOrder(20000))).In(t)
		options := egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t)
		var card, spare *egypay.GatewayOption
		for i := range options {
			o := &options[i]
			if o.Gateway == "backup" && o.Method == "card" {
				card = o
			}
			if o.Gateway == "spare" && spare == nil {
				spare = o
			}
			if o.Gateway == "paymob" || o.Gateway == "kashier" {
				t.Fatalf("unconfigured gateway %s listed", o.Gateway)
			}
		}
		if card == nil || !card.Available || card.Label != "Backup cards" || card.Logo != "backup" ||
			card.Surcharge != gateway.EGPMoney(500) || card.Total != gateway.EGPMoney(20500) ||
			len(card.Fees.Rules) != 1 || card.Fees.Rules[0] != "card processing" {
			t.Fatalf("backup/card option %+v", card)
		}
		if spare == nil || spare.Available || spare.Reason == nil || !strings.Contains(*spare.Reason, "disabled") {
			t.Fatalf("spare option %+v", spare)
		}

		choice := egypay.NewSelection("backup").WithMethod(gateway.Card)
		started := egypaytest.Must(payments.Execute(h.Context, intent.Reference, choice)).In(t)
		if started.Payment.Provider != "backup" || started.Payment.Amount != gateway.EGPMoney(20500) {
			t.Fatalf("executed on %s for %s", started.Payment.Provider, started.Payment.Amount)
		}
		again := egypaytest.Must(payments.Execute(h.Context, intent.Reference, choice)).In(t)
		if !again.Replayed || again.Payment.Reference != started.Payment.Reference {
			t.Fatalf("again: replayed %v, %s", again.Replayed, again.Payment.Reference)
		}
	})
}

func TestScenarioRouting010SecondPaidAttemptIsFlagged(t *testing.T) {
	conformance.Scenario(t, "S-ROUTE-010")
	egypaytest.Engines(t, routingArea, func(t *testing.T, h *egypaytest.Harness) {
		routingFakes(h)
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, egpOrder(30000))).In(t)
		first := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("fake"))).In(t)
		second := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("backup"))).In(t)
		for _, attempt := range []*egypay.StartedPayment{first, second} {
			webhook := fake.PaidWebhook(attempt.Payment.Reference, gateway.EGPMoney(30000))
			expectStatus(t, h.Post("/egypay/webhooks/"+attempt.Payment.Provider, webhook).Code, 200, attempt.Payment.Provider)
		}
		paid := egypaytest.Must(payments.Intent(h.Context, intent.Reference)).In(t)
		if paid.Status != "paid" || paid.PaidTransactionID == nil || *paid.PaidTransactionID != first.Payment.ID {
			t.Fatalf("intent %s, paid by %v (first %d)", paid.Status, paid.PaidTransactionID, first.Payment.ID)
		}
		if p := find(t, h, second.Payment.Reference); p.Status != gateway.StatusPaid || !p.NeedsReview {
			t.Fatalf("second attempt %s, needs_review %v", p.Status, p.NeedsReview)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 2 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if n := egypaytest.Count[egypay.PaymentNeedsReview](h.Events); n != 1 {
			t.Fatalf("PaymentNeedsReview %d", n)
		}
		_, err := payments.Execute(h.Context, intent.Reference, egypay.NewSelection("spare"))
		expectCode(t, err, gateway.CodeInvalidState)
	})
}
