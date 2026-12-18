package egypay_test

import (
	"strings"
	"testing"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

const (
	cardRaceTasks    = 16
	cardRaceCustomer = "01000000000"
	kashierOrdersURL = "https://test-fep.kashier.io/v3/orders"
)

// kashierCardHarnesses runs fn on every engine with kashier configured from its test config.
func kashierCardHarnesses(t *testing.T, fn func(t *testing.T, h *egypaytest.Harness)) {
	config := func() *egypay.Config {
		env := egypaytest.TestEnv("kashier", nil)
		env["EGYPAY_DRIVERS"] = "backup,kashier"
		return egypaytest.Config(env)
	}
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		fn(t, h)
	})
}

// kashierCardProvider answers Kashier's API from its fixtures with the transaction record of
// reference, after the answers in first.
func kashierCardProvider(t *testing.T, reference string, amount100 bool, first [][2]string) *egypaytest.Provider {
	return providerWith(t, "kashier", first, func(_, body string) string {
		body = strings.ReplaceAll(body, `"0000000000"`, `"`+reference+`"`)
		if amount100 {
			body = strings.ReplaceAll(body, `"105"`, `"100"`)
		}
		return body
	})
}

func kashierCustomer() gateway.Customer {
	id := cardRaceCustomer
	return gateway.Customer{ID: &id, FirstName: "Test", LastName: "Customer", Email: "c@example.com", Phone: "0123"}
}

func kashierRequest(reference string, save bool) *gateway.CheckoutRequest {
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
	request.Reference = reference
	request.Customer = kashierCustomer()
	if save {
		request.Options["save_card"] = true
	}
	return request
}

// raceKashierWebhooks delivers request to kashier cardRaceTasks times at once, with inquiries
// mixed in (an inquiry may fail on a transient lock; the webhooks must still settle once).
func raceKashierWebhooks(t *testing.T, h *egypaytest.Harness, request *gateway.IncomingRequest, reference string) {
	t.Helper()
	codes := make([]int, cardRaceTasks)
	parallel(cardRaceTasks, func(i int) {
		if i%4 == 3 {
			_, _ = h.Payments().Sync(h.Context, reference)
			codes[i] = 200
			return
		}
		codes[i] = h.Post("/egypay/webhooks/kashier", request).Code
	})
	for i, code := range codes {
		if code != 200 {
			t.Fatalf("task %d answered %d (%v)", i, code, codes)
		}
	}
}

// settledOnce checks reference is paid with one transition to paid and one status_changed row.
func settledOnce(t *testing.T, h *egypaytest.Harness, reference string) {
	t.Helper()
	payment := find(t, h, reference)
	if payment.Status != gateway.StatusPaid {
		t.Fatalf("%s is %s", reference, payment.Status)
	}
	if n := paidTransitions(t, h, payment.ID); n != 1 {
		t.Fatalf("%s: %d transitions to paid", reference, n)
	}
	if n := statusChangedRows(t, h, payment.ID); n != 1 {
		t.Fatalf("%s: %d status_changed outbox rows", reference, n)
	}
}

func cardsOf(t *testing.T, h *egypaytest.Harness, customer string) int {
	t.Helper()
	n, err := db.Table(store.SavedCards).WhereEq("customer", customer).Count(h.DBContext())
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func ordersSent(p *egypaytest.Provider) int {
	n := 0
	for _, r := range p.Sent() {
		if r.URL == kashierOrdersURL {
			n++
		}
	}
	return n
}

func TestScenarioConcurrency011ParallelKashierWebhooksSaveOneCardAndSettleOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-011")
	kashierCardHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		provider := kashierCardProvider(t, pipelineReference, false, nil)
		h.Context = gateway.WithTransport(h.Context, provider)
		payments := h.Payments()
		reference := egypaytest.Must(payments.Checkout(h.Context, "kashier", kashierRequest(pipelineReference, true))).In(t).Payment.Reference
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("kashier"), egypaytest.Fixture("kashier/webhook_paid.json"))).In(t)
		raceKashierWebhooks(t, h, webhook, reference)
		settledOnce(t, h, reference)
		if n := cardsOf(t, h, cardRaceCustomer); n != 1 {
			t.Fatalf("saved cards %d", n)
		}

		cards := egypaytest.Must(payments.SavedCards(h.Context, cardRaceCustomer)).In(t)
		if len(cards) != 1 {
			t.Fatalf("listed cards %d", len(cards))
		}
		ok := make([]bool, cardRaceTasks)
		parallel(cardRaceTasks, func(i int) {
			_, err := payments.ChargeSavedCard(h.Context, cards[0].ID, kashierRequest("pay_charge", false))
			ok[i] = err == nil
		})
		anyOK := false
		for _, v := range ok {
			anyOK = anyOK || v
		}
		if !anyOK {
			t.Fatal("no charge succeeded")
		}
		settledOnce(t, h, "pay_charge")
		if n := ordersSent(provider); n != 1 {
			t.Fatalf("the provider was charged %d times", n)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 2 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}

func TestScenarioConcurrency013ParallelWebhooksSettleA3DSTokenChargeOnce(t *testing.T) {
	conformance.Scenario(t, "S-CONC-013")
	kashierCardHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		config := egypaytest.TestConfig("kashier")
		payments := h.Payments()
		base := h.Context

		// A card saved by an earlier payment.
		h.Context = gateway.WithTransport(base, kashierCardProvider(t, pipelineReference, true, nil))
		egypaytest.Must(payments.Checkout(h.Context, "kashier", kashierRequest(pipelineReference, true))).In(t)
		paid := egypaytest.Must(egypaytest.SignedWebhook(config, egypaytest.Fixture("kashier/webhook_paid.json"))).In(t)
		expectStatus(t, h.Post("/egypay/webhooks/kashier", paid).Code, 200, "saving webhook")
		cards := egypaytest.Must(payments.SavedCards(h.Context, cardRaceCustomer)).In(t)
		if len(cards) != 1 {
			t.Fatalf("saved cards %d", len(cards))
		}

		// The charge waits for 3-D Secure.
		pending := egypaytest.Fixture("kashier/pay_with_token.json").(map[string]any)
		response := pending["response"].(map[string]any)
		response["status"] = "AUTHENTICATION_INITIATED"
		response["authentication"] = map[string]any{"redirectUrl": "https://test-fep.kashier.io/3ds/abc"}
		h.Context = gateway.WithTransport(base, kashierCardProvider(t, "pay_3ds", true,
			[][2]string{{"*/v3/orders", string(gateway.MustJSON(pending))}}))
		started := egypaytest.Must(payments.ChargeSavedCard(h.Context, cards[0].ID, kashierRequest("pay_3ds", false))).In(t)
		if started.Payment.Status != gateway.StatusRequiresAction {
			t.Fatalf("the 3-D Secure charge is %s", started.Payment.Status)
		}

		webhook := egypaytest.Fixture("kashier/webhook_paid.json").(map[string]any)
		data := webhook["data"].(map[string]any)
		data["merchantOrderId"] = "pay_3ds"
		data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008"
		data["transactionId"] = "TX-3DS"
		signed := egypaytest.Must(egypaytest.SignedWebhook(config, webhook)).In(t)
		raceKashierWebhooks(t, h, signed, "pay_3ds")
		settledOnce(t, h, "pay_3ds")
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 2 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}
