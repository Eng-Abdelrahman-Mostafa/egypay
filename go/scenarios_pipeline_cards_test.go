package egypay_test

import (
	"strings"
	"testing"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

const pipeOrdersURL = "https://test-fep.kashier.io/v3/orders"

// pipeAnswer is a scripted provider answer that wins over the fixtures.
type pipeAnswer struct {
	pattern string
	status  int
	body    string
}

// pipeKashier answers Kashier's API from its fixtures, with the transaction record moved to
// reference, after the answers in first.
func pipeKashier(t *testing.T, reference string, first ...pipeAnswer) *egypaytest.Provider {
	t.Helper()
	p := &egypaytest.Provider{}
	for _, a := range first {
		p.RespondStatus(a.pattern, a.status, []byte(a.body))
	}
	for _, f := range egypaytest.Fixtures {
		if f[1] == "" || !strings.HasPrefix(f[0], "kashier/") {
			continue
		}
		body := rawFixture(t, f[0])
		if f[0] == "kashier/transactions.json" {
			body = strings.ReplaceAll(body, `"0000000000"`, `"`+reference+`"`)
		}
		p.Respond(f[1], []byte(body))
	}
	return p
}

func pipeCustomer(id, phone string) gateway.Customer {
	return gateway.Customer{ID: &id, FirstName: "Test", LastName: "Customer", Email: "customer@example.com", Phone: phone}
}

// pipeSaveCardCheckout is a save-card checkout of 10000 with reference pay_fixture.
func pipeSaveCardCheckout(customer gateway.Customer) *gateway.CheckoutRequest {
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
	request.Reference = pipelineReference
	request.Customer = customer
	request.Options["save_card"] = true
	return request
}

func pipeCharge(reference string, customer gateway.Customer) *gateway.CheckoutRequest {
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
	request.Reference = reference
	request.Customer = customer
	return request
}

// pipeKashierHarnesses runs fn on every engine with kashier configured from its test config and
// an application key for card tokens.
func pipeKashierHarnesses(t *testing.T, fn func(t *testing.T, h *egypaytest.Harness)) {
	pipelineHarnesses(t, "kashier", nil, func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		fn(t, h)
	})
}

// pipeSavedCardCheckout runs the saved-card checkout for customer and posts the signed paid
// webhook (2xx), with provider answering.
func pipeSavedCardCheckout(t *testing.T, h *egypaytest.Harness, provider *egypaytest.Provider, customer gateway.Customer) *gateway.IncomingRequest {
	t.Helper()
	h.Context = gateway.WithTransport(h.Context, provider)
	egypaytest.Must(h.Payments().Checkout(h.Context, "kashier", pipeSaveCardCheckout(customer))).In(t)
	webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("kashier"), egypaytest.Fixture("kashier/webhook_paid.json"))).In(t)
	code, body := postWebhook(h, "kashier", webhook)
	expect2xx(t, code, body, "saved-card webhook")
	if p := find(t, h, pipelineReference); p.Status != gateway.StatusPaid {
		t.Fatalf("saved-card checkout is %s", p.Status)
	}
	return webhook
}

func pipeSent(p *egypaytest.Provider, match func(r *gateway.OutgoingRequest) bool) int {
	n := 0
	for _, r := range p.Sent() {
		if match(r) {
			n++
		}
	}
	return n
}

func TestScenarioPipeline015KashierSavesTheCardThenChargesIt(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-015")
	pipeKashierHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		provider := pipeKashier(t, pipelineReference)
		customer := pipeCustomer("01000000000", "01234567891")
		webhook := pipeSavedCardCheckout(t, h, provider, customer)
		if pipeSent(provider, func(r *gateway.OutgoingRequest) bool { return strings.Contains(r.URL, "/v3/cards/customer") }) == 0 {
			t.Fatal("the customer's cards were not fetched")
		}
		cards := egypaytest.Must(h.Payments().SavedCards(h.Context, "01000000000")).In(t)
		if len(cards) != 1 || cards[0].Provider != "kashier" || cards[0].LastFour == nil || *cards[0].LastFour != "2346" {
			t.Fatalf("cards %#v", cards)
		}
		// The provider retries: one card.
		code, body := postWebhook(h, "kashier", webhook)
		expect2xx(t, code, body, "repeated webhook")
		if n := len(egypaytest.Must(h.Payments().SavedCards(h.Context, "01000000000")).In(t)); n != 1 {
			t.Fatalf("%d cards after the retry", n)
		}

		// Charging it settles on creation, from what Kashier says it charged.
		charged := egypaytest.Must(h.Payments().ChargeSavedCard(h.Context, cards[0].ID, pipeCharge("pay_charge", customer))).In(t)
		if charged.Payment.Status != gateway.StatusPaid || charged.Payment.ProviderReference == nil ||
			*charged.Payment.ProviderReference != "00000000-0000-4000-8000-000000000008" {
			t.Fatalf("charge %s %v", charged.Payment.Status, charged.Payment.ProviderReference)
		}
		tokenSent := pipeSent(provider, func(r *gateway.OutgoingRequest) bool {
			if r.URL != pipeOrdersURL {
				return false
			}
			body, err := gateway.DecodeJSON(r.Body)
			if err != nil {
				return false
			}
			token, _ := gateway.Text(body, "/paymentMethod/card/cardToken")
			return token == "00000000-0000-4000-8000-000000000001"
		})
		if tokenSent != 1 {
			t.Fatalf("%d orders carried the card token", tokenSent)
		}
	})
}

func TestScenarioPipeline016KashierKeepsNoCardMissingFromTheCustomersList(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-016")
	pipeKashierHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		pipeSavedCardCheckout(t, h, pipeKashier(t, pipelineReference), pipeCustomer("another-customer", "0123"))
		if cards := egypaytest.Must(h.Payments().SavedCards(h.Context, "another-customer")).In(t); len(cards) != 0 {
			t.Fatalf("cards %#v", cards)
		}
	})
}

func TestScenarioPipeline017KashierSettlesWhenTheCardLookupFails(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-017")
	answers := []struct {
		status int
		body   string
	}{
		{500, `{"message": "down"}`},
		// Kashier hasn't recorded the payment yet.
		{200, `{"body": []}`},
	}
	for _, answer := range answers {
		pipeKashierHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
			provider := pipeKashier(t, pipelineReference,
				pipeAnswer{"*/v3/payment/sessions/*/payment", answer.status, answer.body},
				pipeAnswer{"*/v2/aggregator/transactions*", answer.status, answer.body})
			// The signed outcome settles it, exactly as without a saved card.
			pipeSavedCardCheckout(t, h, provider, pipeCustomer("01000000000", "01234567891"))
			if cards := egypaytest.Must(h.Payments().SavedCards(h.Context, "01000000000")).In(t); len(cards) != 0 {
				t.Fatalf("cards %#v", cards)
			}
			if n := pipeSent(provider, func(r *gateway.OutgoingRequest) bool { return strings.Contains(r.URL, "/v3/cards/customer") }); n != 0 {
				t.Fatalf("the customer's cards were requested %d times", n)
			}
		})
	}
}

// pipeSavedCard saves the customer's card through the saved-card checkout and returns its id.
func pipeSavedCard(t *testing.T, h *egypaytest.Harness, customer gateway.Customer) int64 {
	t.Helper()
	pipeSavedCardCheckout(t, h, pipeKashier(t, pipelineReference), customer)
	cards := egypaytest.Must(h.Payments().SavedCards(h.Context, "01000000000")).In(t)
	if len(cards) != 1 {
		t.Fatalf("cards %#v", cards)
	}
	return cards[0].ID
}

func TestScenarioPipeline018AmbiguousTokenChargeIsNeverSentTwice(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-018")
	pipeKashierHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		customer := pipeCustomer("01000000000", "01234567891")
		card := pipeSavedCard(t, h, customer)

		// The pay-with-token call breaks after it was sent: Kashier may have charged (its records
		// show the charge, for the amount asked).
		records := egypaytest.Fixture("kashier/transactions.json").(map[string]any)
		record := records["body"].([]any)[0].(map[string]any)
		record["merchantOrderId"] = "pay_charge"
		record["totalAuthorizedAmount"] = "100"
		record["totalCapturedAmount"] = "100"
		provider := pipeKashier(t, "pay_charge",
			pipeAnswer{"*/v3/orders", 502, "bad gateway"},
			pipeAnswer{"*/v2/aggregator/transactions*", 200, string(gateway.MustJSON(records))})
		h.Context = gateway.WithTransport(h.Context, provider)
		_, err := h.Payments().ChargeSavedCard(h.Context, card, pipeCharge("pay_charge", customer))
		ge := gateway.AsError(err)
		if ge == nil || !ge.IsAmbiguous() || ge.AllowsFailover() {
			t.Fatalf("charge error %v (ambiguous and no failover expected)", err)
		}
		payment := find(t, h, "pay_charge")
		if payment.Status != gateway.StatusPending || payment.ProviderReference != nil {
			t.Fatalf("pay_charge %s %v", payment.Status, payment.ProviderReference)
		}
		// Retrying the same reference doesn't charge again.
		_, _ = h.Payments().ChargeSavedCard(h.Context, card, pipeCharge("pay_charge", customer))
		if n := pipeSent(provider, func(r *gateway.OutgoingRequest) bool { return r.URL == pipeOrdersURL }); n != 1 {
			t.Fatalf("%d charges sent", n)
		}

		// Kashier's records show it went through: the sync settles it by the reference.
		synced := egypaytest.Must(h.Payments().Sync(h.Context, "pay_charge")).In(t)
		if synced.Status != gateway.StatusPaid || synced.ProviderReference == nil || *synced.ProviderReference != "00000000-0000-4000-8000-000000000002" {
			t.Fatalf("synced %s %v", synced.Status, synced.ProviderReference)
		}
		if pipeSent(provider, func(r *gateway.OutgoingRequest) bool {
			return strings.Contains(r.URL, "/v2/aggregator/transactions") && strings.Contains(r.URL, "search=pay_charge")
		}) == 0 {
			t.Fatal("the transaction search was not made by the reference")
		}
		if n := pipeSent(provider, func(r *gateway.OutgoingRequest) bool { return strings.Contains(r.URL, "/v3/payment/sessions/") }); n != 0 {
			t.Fatalf("%d session lookups", n)
		}
	})
}

func TestScenarioPipeline019TokenChargeAwaiting3DSSettlesOnce(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-019")
	pipeKashierHarnesses(t, func(t *testing.T, h *egypaytest.Harness) {
		card := pipeSavedCard(t, h, pipeCustomer("01000000000", "01234567891"))

		pending := egypaytest.Fixture("kashier/pay_with_token.json").(map[string]any)
		response := pending["response"].(map[string]any)
		response["status"] = "AUTHENTICATION_INITIATED"
		response["authentication"] = map[string]any{"redirectUrl": "https://test-fep.kashier.io/3ds/abc"}
		h.Context = gateway.WithTransport(h.Context, pipeKashier(t, "pay_3ds", pipeAnswer{"*/v3/orders", 200, string(gateway.MustJSON(pending))}))
		started := egypaytest.Must(h.Payments().ChargeSavedCard(h.Context, card, pipeCharge("pay_3ds", pipeCustomer("01000000000", "0123")))).In(t)
		if started.Payment.Status != gateway.StatusRequiresAction {
			t.Fatalf("charge %s", started.Payment.Status)
		}

		// The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
		paid := egypaytest.Fixture("kashier/webhook_paid.json").(map[string]any)
		data := paid["data"].(map[string]any)
		data["merchantOrderId"] = "pay_3ds"
		data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008"
		data["transactionId"] = "TX-3DS"
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("kashier"), paid)).In(t)
		for range 2 {
			code, body := postWebhook(h, "kashier", webhook)
			expect2xx(t, code, body, "3-D Secure webhook")
		}
		if p := find(t, h, "pay_3ds"); p.Status != gateway.StatusPaid {
			t.Fatalf("pay_3ds %s", p.Status)
		}
		n, err := db.Table(store.Events).WhereEq("payment_transaction_id", started.Payment.ID).WhereEq("to_status", "paid").Count(h.DBContext())
		if err != nil || n != 1 {
			t.Fatalf("%d history rows to paid (%v)", n, err)
		}
	})
}
