package egypay_test

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// withAppKey gives the harness's manager a fresh application key for card tokens and payout
// destinations.
func withAppKey(t *testing.T, h *egypaytest.Harness) *settings.Crypt {
	t.Helper()
	crypt := egypaytest.Must(settings.NewCrypt(settings.GenerateKey(settings.AES256CBC))).In(t)
	h.Egypay.SetEncrypter(crypt)
	return crypt
}

func cardCustomer(id string) gateway.Customer {
	return gateway.Customer{ID: &id, FirstName: "Mona", LastName: "Adel", Email: "mona@example.test", Phone: "+201000000000"}
}

func cardCheckout(minor int64, customer string, save bool) *gateway.CheckoutRequest {
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(minor))
	request.Customer = cardCustomer(customer)
	if save {
		request.Options["save_card"] = true
	}
	return request
}

// saveACard checks out 1000 for customer with save_card and settles it with a signed webhook
// carrying the fake's token for the reference.
func saveACard(t *testing.T, h *egypaytest.Harness, customer string) string {
	t.Helper()
	reference := egypaytest.Must(h.Payments().Checkout(h.Context, "fake", cardCheckout(1000, customer, true))).In(t).Payment.Reference
	webhook := fake.Webhook(fake.TestSecret, map[string]any{
		"reference": reference, "status": "paid", "amount_minor": 1000, "currency": "EGP",
		"card_token": fake.TokenFor(reference), "card_last_four": "4242", "card_brand": "visa",
	})
	expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "saving webhook")
	return reference
}

func TestScenarioCards001SavedCardIsChargedOnItsGatewayForItsCustomerOnly(t *testing.T) {
	conformance.Scenario(t, "S-CARD-001")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		payments := h.Payments()
		first := saveACard(t, h, "cust-1")

		cards := egypaytest.Must(payments.SavedCards(h.Context, "cust-1")).In(t)
		if len(cards) != 1 {
			t.Fatalf("cards %d", len(cards))
		}
		card := cards[0]
		if card.LastFour == nil || *card.LastFour != "4242" || card.Provider != "fake" || card.Reference != first {
			t.Fatalf("card %#v last four %v", card, card.LastFour)
		}
		if card.Token == nil || *card.Token == fake.TokenFor(first) || strings.Contains(*card.Token, fake.TokenFor(first)) {
			t.Fatal("the token is stored in plain text")
		}
		var serialized map[string]any
		if err := json.Unmarshal(egypaytest.Must(json.Marshal(card)).In(t), &serialized); err != nil {
			t.Fatal(err)
		}
		if _, ok := serialized["token"]; ok {
			t.Fatal("the serialized card has its token")
		}

		again := fake.Webhook(fake.TestSecret, map[string]any{"event_id": "evt_again", "reference": first, "status": "paid",
			"amount_minor": 1000, "currency": "EGP", "card_token": fake.TokenFor(first)})
		expectStatus(t, h.Post("/egypay/webhooks/fake", again).Code, 200, "second webhook")
		if n := len(egypaytest.Must(payments.SavedCards(h.Context, "cust-1")).In(t)); n != 1 {
			t.Fatalf("cards after the second webhook %d", n)
		}

		charged := egypaytest.Must(payments.ChargeSavedCard(h.Context, card.ID, cardCheckout(7500, "cust-1", false))).In(t)
		if charged.Payment.Status != gateway.StatusPaid || charged.Payment.Provider != "fake" {
			t.Fatalf("charge %s on %s", charged.Payment.Status, charged.Payment.Provider)
		}
		charges := h.Fake.SavedCardCharges()
		if len(charges) != 1 || charges[0].Reference != charged.Payment.Reference || charges[0].Token != fake.TokenFor(first) {
			t.Fatalf("charges %+v", charges)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 2 {
			t.Fatalf("PaymentSucceeded %d", n)
		}

		_, err := payments.ChargeSavedCard(h.Context, card.ID, cardCheckout(7500, "cust-2", false))
		expectCode(t, err, gateway.CodeInvalidRequest)

		if err := payments.DeleteSavedCard(h.Context, card.ID); err != nil {
			t.Fatal(err)
		}
		if n := len(egypaytest.Must(payments.SavedCards(h.Context, "cust-1")).In(t)); n != 0 {
			t.Fatalf("cards after deleting %d", n)
		}
		_, err = payments.ChargeSavedCard(h.Context, card.ID, cardCheckout(7500, "cust-1", false))
		expectCode(t, err, gateway.CodeNotFound)
	})
}

func TestScenarioCards002CardsAreKeptOnlyWhenAskedAndForAPaymentThatSucceeded(t *testing.T) {
	conformance.Scenario(t, "S-CARD-002")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		payments := h.Payments()
		reference := egypaytest.Must(payments.Checkout(h.Context, "fake", cardCheckout(1000, "cust-3", false))).In(t).Payment.Reference
		webhook := fake.Webhook(fake.TestSecret, map[string]any{"reference": reference, "status": "paid",
			"amount_minor": 1000, "currency": "EGP", "card_token": "tok_x"})
		expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "paid webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		if n := len(egypaytest.Must(payments.SavedCards(h.Context, "cust-3")).In(t)); n != 0 {
			t.Fatalf("a card was saved without being asked (%d)", n)
		}

		reference = egypaytest.Must(payments.Checkout(h.Context, "fake", cardCheckout(1000, "cust-3", true))).In(t).Payment.Reference
		webhook = fake.Webhook(fake.TestSecret, map[string]any{"reference": reference, "status": "failed", "card_token": "tok_y"})
		expectStatus(t, h.Post("/egypay/webhooks/fake", webhook).Code, 200, "failed webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusFailed {
			t.Fatalf("payment %s", p.Status)
		}
		if n := len(egypaytest.Must(payments.SavedCards(h.Context, "cust-3")).In(t)); n != 0 {
			t.Fatalf("a failed payment saved a card (%d)", n)
		}
		if n := h.Count("payment_saved_cards"); n != 0 {
			t.Fatalf("saved card rows %d", n)
		}
	})
}

func TestScenarioCards003PayoutsAreIdempotentAndNeverResentWhenTheOutcomeIsUnknown(t *testing.T) {
	conformance.Scenario(t, "S-CARD-003")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		crypt := withAppKey(t, h)
		payouts := egypay.NewFakePayouts()
		h.Egypay.ExtendPayouts(payouts)
		service := h.Payments().Payouts()
		request := func() *egypay.PayoutRequest {
			return egypay.NewPayoutRequest(gateway.EGPMoney(25000), "wallet", "01012345678", "payout-1").WithRecipientName("Mona Adel")
		}

		sent := egypaytest.Must(service.Send(h.Context, "fake", request())).In(t)
		if sent.DestinationHint == nil || *sent.DestinationHint != "…5678" {
			t.Fatalf("hint %v", sent.DestinationHint)
		}
		if sent.Destination == "01012345678" || strings.Contains(sent.Destination, "5678") {
			t.Fatal("the destination is stored in plain text")
		}
		if plain := egypaytest.Must(crypt.DecryptString(sent.Destination)).In(t); plain != "01012345678" {
			t.Fatalf("decrypted destination %q", plain)
		}
		var serialized map[string]any
		if err := json.Unmarshal(egypaytest.Must(json.Marshal(sent)).In(t), &serialized); err != nil {
			t.Fatal(err)
		}
		if _, ok := serialized["destination"]; ok {
			t.Fatal("the serialized payout has its destination")
		}
		if s := request().String(); strings.Contains(s, "01012345678") {
			t.Fatalf("the request prints its destination: %s", s)
		}

		again := egypaytest.Must(service.Send(h.Context, "fake", request())).In(t)
		if again.Reference != sent.Reference || len(payouts.Sent()) != 1 {
			t.Fatalf("second send %s (%d sent)", again.Reference, len(payouts.Sent()))
		}

		_, err := service.Send(h.Context, "fake", egypay.NewPayoutRequest(gateway.EGPMoney(25000), "wallet", "01099999999", "payout-1"))
		expectCode(t, err, gateway.CodeIdempotencyConflict)

		payouts.FailNext(gateway.ErrTimedOut("fake"))
		second := func() *egypay.PayoutRequest {
			return egypay.NewPayoutRequest(gateway.EGPMoney(1000), "wallet", "01011111111", "payout-2")
		}
		if _, err := service.Send(h.Context, "fake", second()); err == nil {
			t.Fatal("a timed out payout reported success")
		}
		pending := egypaytest.Must(service.Send(h.Context, "fake", second())).In(t)
		if pending.PayoutStatus() != egypay.PayoutPending || pending.LastError == nil {
			t.Fatalf("payout %s (last error %v)", pending.Status, pending.LastError)
		}
		if n := len(payouts.Sent()); n != 1 {
			t.Fatalf("provider sends %d", n)
		}

		payouts.SetStatus(pending.Reference, egypay.PayoutSucceeded)
		done := egypaytest.Must(service.Sync(h.Context, pending.Reference)).In(t)
		if done.PayoutStatus() != egypay.PayoutSucceeded || done.CompletedAt == nil {
			t.Fatalf("synced payout %s completed %v", done.Status, done.CompletedAt)
		}
		if h.Count("payment_payouts") != 2 {
			t.Fatalf("payout rows %d", h.Count("payment_payouts"))
		}
	})
}

func TestScenarioCards004PayoutProviderCallsAreRefusedInsideADatabaseTransaction(t *testing.T) {
	conformance.Scenario(t, "S-CARD-004")
	egypaytest.Engines(t, nil, func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		payouts := egypay.NewFakePayouts()
		h.Egypay.ExtendPayouts(payouts)
		service := h.Payments().Payouts()
		request := func() *egypay.PayoutRequest {
			return egypay.NewPayoutRequest(gateway.EGPMoney(5000), "wallet", "01012345678", "payout-tx")
		}

		// The refusal is kept and the transaction commits, so a row written before the check
		// would stay.
		var refused error
		err := store.Transaction(h.Egypay.Bind(h.Context), func(ctx context.Context) error {
			_, refused = service.Send(ctx, "fake", request())
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		expectCode(t, refused, gateway.CodeFramework)
		if n := len(payouts.Sent()); n != 0 {
			t.Fatalf("the provider got %d sends inside a transaction", n)
		}
		if n := h.Count("payment_payouts"); n != 0 {
			t.Fatalf("a refused send stored %d payouts", n)
		}

		sent := egypaytest.Must(service.Send(h.Context, "fake", request())).In(t)
		if n := len(payouts.Sent()); n != 1 {
			t.Fatalf("provider sends %d", n)
		}
		if sent.PayoutStatus() != egypay.PayoutPending {
			t.Fatalf("payout %s", sent.Status)
		}

		payouts.SetStatus(sent.Reference, egypay.PayoutSucceeded)
		err = store.Transaction(h.Egypay.Bind(h.Context), func(ctx context.Context) error {
			_, refused = service.Sync(ctx, sent.Reference)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		expectCode(t, refused, gateway.CodeFramework)
		still := egypaytest.Must(service.Find(h.Context, sent.Reference)).In(t)
		if still == nil || still.PayoutStatus() != egypay.PayoutPending {
			t.Fatalf("payout after a refused sync %+v", still)
		}

		done := egypaytest.Must(service.Sync(h.Context, sent.Reference)).In(t)
		if done.PayoutStatus() != egypay.PayoutSucceeded {
			t.Fatalf("synced payout %s", done.Status)
		}
	})
}
