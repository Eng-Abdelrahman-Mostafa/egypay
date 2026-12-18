package egypay_test

import (
	"net/url"
	"testing"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
)

const pipelineReference = "pay_fixture"

// postWebhook posts a provider's webhook (its query, headers and body) to the driver's route.
func postWebhook(h *egypaytest.Harness, driver string, request *gateway.IncomingRequest) (int, string) {
	path := "/egypay/webhooks/" + driver
	if len(request.Query) > 0 {
		query := url.Values{}
		for _, pair := range request.Query {
			query.Add(pair.Name, pair.Value)
		}
		path += "?" + query.Encode()
	}
	response := h.Post(path, request)
	return response.Code, response.Body.String()
}

// settles checks out 10000 EGP on driver against its fixtures, then posts the signed paid
// webhook twice: the payment is paid, and stays paid.
func settles(t *testing.T, driver string, options map[string]string) {
	config := func() *egypay.Config { return egypaytest.Config(egypaytest.TestEnv(driver, options)) }
	egypaytest.Engines(t, config, func(t *testing.T, h *egypaytest.Harness) {
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider(driver))
		request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
		request.Reference = pipelineReference
		request.Customer = gateway.Customer{FirstName: "Test", LastName: "Customer", Email: "customer@example.com", Phone: "01234567891"}
		started := egypaytest.Must(h.Payments().Checkout(h.Context, driver, request)).In(t)
		if started.Payment.Status != gateway.StatusPending {
			t.Fatalf("checkout %s", started.Payment.Status)
		}
		folder := driver
		if driver == "paymob_legacy" {
			folder = "paymob"
		}
		signing := egypaytest.TestConfig(driver)
		for k, v := range options {
			signing.Option(k, v)
		}
		webhook := egypaytest.Must(egypaytest.SignedWebhook(signing, egypaytest.Fixture(folder+"/webhook_paid.json"))).In(t)
		for attempt := range 2 {
			code, body := postWebhook(h, driver, webhook)
			if code < 200 || code > 299 {
				receipts := h.Receipts()
				errors := []string{}
				for _, r := range receipts {
					if r.LastError != nil {
						errors = append(errors, *r.LastError)
					}
				}
				t.Fatalf("webhook %d answered %d %s; receipt errors %v", attempt, code, body, errors)
			}
			if p := find(t, h, pipelineReference); p.Status != gateway.StatusPaid {
				t.Fatalf("after webhook %d the payment is %s", attempt, p.Status)
			}
		}
	})
}

func TestScenarioPipeline001Paymob(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-001")
	settles(t, "paymob", nil)
}

func TestScenarioPipeline002PaymobLegacy(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-002")
	settles(t, "paymob_legacy", map[string]string{"integration_ids": "card=4097558", "iframe_id": "830123"})
}

func TestScenarioPipeline003Fawry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-003")
	settles(t, "fawry", nil)
}

func TestScenarioPipeline004Kashier(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-004")
	settles(t, "kashier", nil)
}
