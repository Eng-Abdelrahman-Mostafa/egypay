package egypay_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"go.laravel.com/db"
	"go.laravel.com/laraveltest"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// twoRules: `fake` takes Egyptian customers in EGP; `intl` (a fake that only takes USD) everyone
// else.
const twoRules = `{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}`

func rulesEnv(extra map[string]string) map[string]string {
	return mergeEnv(mergeEnv(egypaytest.Env(), map[string]string{
		"EGYPAY_DRIVERS":         "intl",
		"EGYPAY_INTL_DRIVER":     "fake",
		"EGYPAY_INTL_SECRET":     fake.TestSecret,
		"EGYPAY_INTL_CURRENCIES": "USD",
		"EGYPAY_FX_RATES":        "USD:EGP=48.25",
	}), extra)
}

func rulesArea(extra map[string]string) func() *egypay.Config {
	return func() *egypay.Config { return egypay.FromEnv(egypay.MapEnv(rulesEnv(extra))) }
}

var withTwoRules = rulesArea(map[string]string{"EGYPAY_ROUTING_RULES": twoRules})

func countryOrder(minor int64, country string) *gateway.CheckoutRequest {
	request := egpOrder(minor)
	if country != "" {
		request.Customer.Country = &country
	}
	return request
}

func usd(minor int64) gateway.Money { return gateway.NewMoney(minor, "USD") }

func rulesFakes(h *egypaytest.Harness) (*fake.Gateway, *fake.Gateway) {
	h.Fake = h.Egypay.Fake("fake")
	return h.Fake, h.Egypay.Fake("intl")
}

func optionOf(options []egypay.GatewayOption, gatewayName string) *egypay.GatewayOption {
	for i := range options {
		if options[i].Gateway == gatewayName {
			return &options[i]
		}
	}
	return nil
}

func TestScenarioRules001EgyptianCustomerPaysLocally(t *testing.T) {
	conformance.Scenario(t, "S-RULE-001")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		local, intl := rulesFakes(h)
		started := egypaytest.Must(h.Payments().CheckoutRouted(h.Context, countryOrder(100000, "EG"), nil)).In(t)
		p := started.Payment
		if p.Provider != "fake" || p.Amount != gateway.EGPMoney(100000) || p.BaseAmount != nil ||
			p.RoutingRule == nil || *p.RoutingRule != "egypt" {
			t.Fatalf("payment %s %s base %v rule %v", p.Provider, p.Amount, p.BaseAmount, p.RoutingRule)
		}
		if started.Intent.Country == nil || *started.Intent.Country != "EG" || started.Intent.RulesHash == nil {
			t.Fatalf("intent country %v hash %v", started.Intent.Country, started.Intent.RulesHash)
		}
		checkouts(t, local, 1, "fake")
		checkouts(t, intl, 0, "intl")
	})
}

func TestScenarioRules002ForeignCustomerPaysInUSD(t *testing.T) {
	conformance.Scenario(t, "S-RULE-002")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		local, _ := rulesFakes(h)
		payments := h.Payments()
		p := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(100000, "de"), nil)).In(t).Payment
		// 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
		if p.Provider != "intl" || p.Amount != usd(2073) || p.BaseAmount == nil || *p.BaseAmount != gateway.EGPMoney(100000) ||
			p.FxQuoteID == nil || p.RoutingRule == nil || *p.RoutingRule != "world" {
			t.Fatalf("payment %s %s base %v quote %v rule %v", p.Provider, p.Amount, p.BaseAmount, p.FxQuoteID, p.RoutingRule)
		}
		checkouts(t, local, 0, "fake")
		expectStatus(t, h.Post("/egypay/webhooks/intl", fake.PaidWebhook(p.Reference, p.Amount)).Code, 200, "paid webhook")
		if got := find(t, h, p.Reference); got.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", got.Status)
		}

		// Another foreign order, answered with the intent's EGP amount: a mismatch.
		other := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(50000, "FR"), nil)).In(t).Payment
		h.Post("/egypay/webhooks/intl", fake.PaidWebhook(other.Reference, gateway.EGPMoney(50000)))
		if got := find(t, h, other.Reference); got.Status == gateway.StatusPaid {
			t.Fatal("a webhook in the wrong currency settled the payment")
		}
	})
}

func TestScenarioRules003RateStaysLockedOnTheIntent(t *testing.T) {
	conformance.Scenario(t, "S-RULE-003")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		rulesFakes(h)
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, keyed(countryOrder(100000, "US"), "order-7"))).In(t)
		first := optionOf(egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t), "intl")
		if first == nil || first.Total.Minor != 2073 || first.BaseAmount == nil || *first.BaseAmount != gateway.EGPMoney(100000) || first.Rate == nil {
			t.Fatalf("intl option %+v", first)
		}

		// The rate source moves; the intent keeps its quote.
		rates, err := fx.ParseStaticRates("USD:EGP=50")
		if err != nil {
			t.Fatal(err)
		}
		h.Egypay.SetRates(rates)
		again := optionOf(egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t), "intl")
		if again == nil || again.Total.Minor != 2073 {
			t.Fatalf("intl option after the rate moved %+v", again)
		}
		decision := egypaytest.Must(payments.Decision(h.Context, intent.Reference)).In(t)
		if decision == nil || decision.RouteRule == nil || *decision.RouteRule != "world" ||
			decision.Candidate("intl") == nil || decision.Candidate("intl").Quote == nil {
			t.Fatalf("decision %+v", decision)
		}

		// A fresh intent gets the new rate.
		other := egypaytest.Must(payments.CreateIntent(h.Context, countryOrder(100000, "US"))).In(t)
		fresh := optionOf(egypaytest.Must(payments.Options(h.Context, other.Reference)).In(t), "intl")
		if fresh == nil || fresh.Total.Minor != 2000 {
			t.Fatalf("fresh intl option %+v", fresh)
		}
	})
}

func TestScenarioRules004UnknownCountryTakesTheDefaultRoute(t *testing.T) {
	conformance.Scenario(t, "S-RULE-004")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		local, intl := rulesFakes(h)
		payments := h.Payments()
		started := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(100000, ""), nil)).In(t)
		if started.Payment.Provider != "fake" || started.Payment.RoutingRule != nil {
			t.Fatalf("provider %s rule %v", started.Payment.Provider, started.Payment.RoutingRule)
		}
		checkouts(t, local, 1, "fake")
		checkouts(t, intl, 0, "intl")
		decision := egypaytest.Must(payments.Decision(h.Context, started.Intent.Reference)).In(t)
		if decision == nil || decision.Country.Value != nil {
			t.Fatalf("decision %+v", decision)
		}
		for _, step := range decision.Steps {
			if step.Matched {
				t.Fatalf("matched step %+v", step)
			}
		}
	})
}

func TestScenarioRules005ExecuteRefusesAGatewayTheDecisionDoesNotOffer(t *testing.T) {
	conformance.Scenario(t, "S-RULE-005")
	rules := `{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }`
	egypaytest.Engines(t, rulesArea(map[string]string{"EGYPAY_ROUTING_RULES": rules}), func(t *testing.T, h *egypaytest.Harness) {
		_, intl := rulesFakes(h)
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, countryOrder(10000, "EG"))).In(t)
		_, err := payments.Execute(h.Context, intent.Reference, egypay.NewSelection("intl"))
		expectCode(t, err, gateway.CodeNotAllowed)
		if status := gateway.AsError(err).WebhookStatus(); status != http.StatusForbidden {
			t.Fatalf("webhook status %d", status)
		}
		checkouts(t, intl, 0, "intl")
		denied := optionOf(egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t), "intl")
		if denied == nil || denied.Available || denied.Reason == nil || *denied.Reason != "denied_by:no-intl-for-egypt" {
			t.Fatalf("intl option %+v", denied)
		}
		started := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("fake"))).In(t)
		if started.Payment.Provider != "fake" {
			t.Fatalf("provider %s", started.Payment.Provider)
		}
	})
}

func mustRules(t *testing.T, text string) routing.RuleSet {
	t.Helper()
	set, err := routing.ParseRuleSet([]byte(text))
	if err != nil {
		t.Fatal(err)
	}
	return set
}

func TestScenarioRules006LockedCentralRuleBeatsTheTenants(t *testing.T) {
	conformance.Scenario(t, "S-RULE-006")
	egypaytest.Engines(t, rulesArea(nil), func(t *testing.T, h *egypaytest.Harness) {
		local, intl := rulesFakes(h)
		central := mustRules(t, `{ "version": "1", "rules": [
            { "id": "sanctions", "kind": "constrain", "locked": true,
              "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
              "then": { "deny": ["intl"] } },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "fake" } ] } } ] }`)
		// The tenant replaces both: the unlocked route is theirs, the locked rule stays.
		tenant := mustRules(t, `{ "version": "1", "rules": [
            { "id": "sanctions", "enabled": false },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }`)
		h.Egypay.SetRulesSources(egypay.NewStaticRules().Central(central).Tenant("7", tenant))
		// The tenant's own merchant accounts.
		h.Egypay.ResolveCredentialsWith(egypay.CredentialsFunc(func(_ context.Context, _ gateway.Owner, name string, base *egypay.Config) (*gateway.DriverConfig, error) {
			return base.Driver(name).Credential("secret", fake.TestSecret), nil
		}))
		payments := h.Payments().Scope(egypay.TenantScope("7"))

		german := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(50000, "DE"), nil)).In(t)
		if german.Payment.Provider != "intl" || german.Payment.Amount.Currency != "USD" {
			t.Fatalf("German order on %s in %s", german.Payment.Provider, german.Payment.Amount.Currency)
		}
		american := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(50000, "US"), nil)).In(t)
		if american.Payment.Provider != "fake" {
			t.Fatalf("American order on %s", american.Payment.Provider)
		}
		decision := egypaytest.Must(payments.Decision(h.Context, american.Intent.Reference)).In(t)
		if !slices.Equal(decision.Constraints, []string{"sanctions"}) {
			t.Fatalf("constraints %v", decision.Constraints)
		}
		if !slices.ContainsFunc(decision.Dropped, func(c routing.Candidate) bool {
			return c.Gateway == "intl" && c.Reason != nil && *c.Reason == "denied_by:sanctions"
		}) {
			t.Fatalf("dropped %+v", decision.Dropped)
		}
		checkouts(t, intl, 1, "intl")
		checkouts(t, local, 1, "fake")
		report := egypaytest.Must(payments.ValidateRoutingRules(h.Context)).In(t)
		if !slices.ContainsFunc(report.Warnings, func(d routing.Diagnostic) bool {
			return d.Code == "locked_override_ignored" && d.Rule != nil && *d.Rule == "sanctions"
		}) {
			t.Fatalf("warnings %+v", report.Warnings)
		}
	})
}

func TestScenarioRules007IntentOpenedBeforeAnyRuleIsDecidedWhenUsed(t *testing.T) {
	conformance.Scenario(t, "S-RULE-007")
	egypaytest.Engines(t, rulesArea(nil), func(t *testing.T, h *egypaytest.Harness) {
		rulesFakes(h)
		payments := h.Payments()
		intent := egypaytest.Must(payments.CreateIntent(h.Context, countryOrder(100000, "FR"))).In(t)
		if intent.RulesHash != nil {
			t.Fatal("an intent without rules has a rules hash")
		}
		if decision := egypaytest.Must(payments.Decision(h.Context, intent.Reference)).In(t); decision != nil {
			t.Fatalf("decision without rules %+v", decision)
		}

		// Rules arrive; the open intent is decided the next time it is used.
		h.Egypay.SetRulesSources(egypay.NewStaticRules().Central(mustRules(t, twoRules)))
		options := egypaytest.Must(payments.Options(h.Context, intent.Reference)).In(t)
		if o := optionOf(options, "intl"); o == nil || !o.Available {
			t.Fatalf("intl option %+v", o)
		}
		stored := egypaytest.Must(payments.Intent(h.Context, intent.Reference)).In(t)
		if stored.Country == nil || *stored.Country != "FR" || stored.RulesHash == nil {
			t.Fatalf("stored intent country %v hash %v", stored.Country, stored.RulesHash)
		}
		started := egypaytest.Must(payments.Execute(h.Context, intent.Reference, egypay.NewSelection("intl"))).In(t)
		if started.Payment.Amount != usd(2073) {
			t.Fatalf("amount %s", started.Payment.Amount)
		}
	})
}

func TestScenarioRules008SimulateExplainsWithoutStoring(t *testing.T) {
	conformance.Scenario(t, "S-RULE-008")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		rulesFakes(h)
		quotes := h.Count(store.Quotes)
		intents := h.Count(store.Intents)
		decision := egypaytest.Must(h.Payments().Simulate(h.Context, routing.NewContext(gateway.EGPMoney(100000)).WithCountry("SA"))).In(t)
		if decision.RouteRule == nil || *decision.RouteRule != "world" {
			t.Fatalf("route rule %v", decision.RouteRule)
		}
		candidate := decision.Candidate("intl")
		if candidate == nil || candidate.Amount == nil || *candidate.Amount != usd(2073) || candidate.Quote != nil {
			t.Fatalf("intl candidate %+v", candidate)
		}
		route, _ := decision.Trace()["route"].(map[string]any)
		if rule, _ := route["rule"].(*string); rule == nil || *rule != "world" {
			t.Fatalf("trace route %+v", route)
		}
		if h.Count(store.Quotes) != quotes || h.Count(store.Intents) != intents {
			t.Fatal("simulate stored something")
		}
	})
}

func TestScenarioRules009UnreadableConfiguredRulesFailClosed(t *testing.T) {
	conformance.Scenario(t, "S-RULE-009")
	egypaytest.Engines(t, rulesArea(map[string]string{"EGYPAY_ROUTING_RULES": "{ not json"}), func(t *testing.T, h *egypaytest.Harness) {
		local, intl := rulesFakes(h)
		_, err := h.Payments().CheckoutRouted(h.Context, countryOrder(10000, "EG"), nil)
		expectCode(t, err, gateway.CodeConfig)
		checkouts(t, local, 0, "fake")
		checkouts(t, intl, 0, "intl")
	})
}

func TestScenarioRules010BaseCurrencyRefundTakesTheProportionalShare(t *testing.T) {
	conformance.Scenario(t, "S-RULE-010")
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		rulesFakes(h)
		payments := h.Payments()
		p := egypaytest.Must(payments.CheckoutRouted(h.Context, countryOrder(100000, "GB"), nil)).In(t).Payment
		expectStatus(t, h.Post("/egypay/webhooks/intl", fake.PaidWebhook(p.Reference, p.Amount)).Code, 200, "paid webhook")
		if p.Amount != usd(2073) {
			t.Fatalf("amount %s", p.Amount)
		}
		// A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
		first := egypaytest.Must(payments.RefundInBase(h.Context, p.Reference, gateway.EGPMoney(33333), gateway.NewRefundRequest(gateway.EGPMoney(0)))).In(t)
		if first.AmountMinor != 691 || first.Currency != "USD" || first.BaseAmountMinor == nil || *first.BaseAmountMinor != 33333 {
			t.Fatalf("first refund %d %s base %v", first.AmountMinor, first.Currency, first.BaseAmountMinor)
		}
		rest := egypaytest.Must(payments.RefundInBase(h.Context, p.Reference, gateway.EGPMoney(66667), gateway.NewRefundRequest(gateway.EGPMoney(0)))).In(t)
		if rest.AmountMinor != 1382 {
			t.Fatalf("second refund %d", rest.AmountMinor)
		}
		rows, err := db.Table(store.Refunds).OrderBy("id").Get[store.PaymentRefund](h.DBContext())
		if err != nil || len(rows) != 2 || rows[0].AmountMinor+rows[1].AmountMinor != 2073 ||
			rows[0].BaseAmountMinor == nil || *rows[0].BaseAmountMinor != 33333 {
			t.Fatalf("refund rows %+v %v", rows, err)
		}
	})
}

func TestScenarioRules011RoutingCommands(t *testing.T) {
	conformance.Scenario(t, "S-RULE-011")
	client := newApp(t, nil, laraveltest.Env(rulesEnv(map[string]string{"EGYPAY_ROUTING_RULES": twoRules})))
	e := egypay.From(client.Context())
	e.Fake("fake")
	e.Fake("intl")
	client.Command("egypay:routing:simulate --amount 1000.00 --country DE").AssertSuccessful().
		AssertOutputContains("rule world").AssertOutputContains("intl").AssertOutputContains("20.73 USD")
	client.Command("egypay:routing:simulate --amount 1000.00 --country EG --json").AssertSuccessful().
		AssertOutputContains(`"route_rule": "egypt"`)
	client.Command("egypay:routing:validate").AssertSuccessful().AssertOutputContains("central: ok")
	client.Command("egypay:routing:export").AssertSuccessful().
		AssertOutputContains("current-route").AssertOutputContains("listed_then_configured")

	// A rule naming a gateway that doesn't exist fails validation.
	broken := `{"version": "1", "rules": [{"id": "x", "kind": "route",
        "then": {"gateways": [{"gateway": "nowhere"}]}}]}`
	client = newApp(t, nil, laraveltest.Env(rulesEnv(map[string]string{"EGYPAY_ROUTING_RULES": broken})))
	egypay.From(client.Context()).Fake("fake")
	client.Command("egypay:routing:validate").AssertFailed().AssertErrorOutputContains("unknown_gateway")
}

func adminRequest(h *egypaytest.Harness, method, path, body string, admin bool) *httptest.ResponseRecorder {
	request := httptest.NewRequestWithContext(h.Context, method, path, strings.NewReader(body))
	request.Header.Set("Content-Type", "application/json")
	if admin {
		request.Header.Set("x-admin", "yes")
	}
	w := httptest.NewRecorder()
	h.Egypay.Handler().ServeHTTP(w, request)
	return w
}

func decodeBody(t *testing.T, w *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var out map[string]any
	if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
		t.Fatalf("body %q: %v", w.Body.String(), err)
	}
	return out
}

func TestScenarioRules012RoutingAdminRoutesAreOptInAndGated(t *testing.T) {
	conformance.Scenario(t, "S-RULE-012")
	body := `{"amount": {"minor": "100000", "currency": "EGP"}, "country_signals": {"explicit": "DE"}}`
	egypaytest.Engines(t, withTwoRules, func(t *testing.T, h *egypaytest.Harness) {
		// Off by default.
		expectStatus(t, adminRequest(h, http.MethodPost, "/egypay/routing/simulate", `{"amount": {"minor": "100000", "currency": "EGP"}}`, true).Code, 404, "admin routes off")
	})
	on := rulesArea(map[string]string{
		"EGYPAY_ROUTING_RULES":        twoRules,
		"EGYPAY_ROUTING_ADMIN_ROUTES": "true",
		"EGYPAY_ROUTING_RULES_TABLE":  "true",
	})
	egypaytest.Engines(t, on, func(t *testing.T, h *egypaytest.Harness) {
		rulesFakes(h)
		// On, but no gate: refused.
		expectStatus(t, adminRequest(h, http.MethodPost, "/egypay/routing/simulate", body, true).Code, 403, "no gate")

		h.Egypay.SetRoutingAdminGate(func(_ context.Context, request egypay.AdminRequest) (string, bool) {
			return "ops", request.Header("x-admin") == "yes"
		})
		expectStatus(t, adminRequest(h, http.MethodPost, "/egypay/routing/simulate", body, false).Code, 403, "without the header")
		response := adminRequest(h, http.MethodPost, "/egypay/routing/simulate", body, true)
		expectStatus(t, response.Code, 200, "simulate")
		decision := decodeBody(t, response)
		candidates, _ := decision["candidates"].([]any)
		first, _ := candidates[0].(map[string]any)
		if decision["route_rule"] != "world" || first["gateway"] != "intl" {
			t.Fatalf("decision %v", decision)
		}

		response = adminRequest(h, http.MethodGet, "/egypay/routing/rules", "", true)
		expectStatus(t, response.Code, 200, "rules")
		if rules, _ := decodeBody(t, response)["rules"].([]any); len(rules) != 2 {
			t.Fatalf("%d rules", len(rules))
		}

		// A rule with errors is refused and not stored.
		response = adminRequest(h, http.MethodPut, "/egypay/routing/rules/promo", `{"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}`, true)
		expectStatus(t, response.Code, 422, "a broken rule")
		errs, _ := decodeBody(t, response)["errors"].([]any)
		if len(errs) == 0 || errs[0].(map[string]any)["code"] != "unknown_gateway" {
			t.Fatalf("errors %v", errs)
		}
		if n := h.Count(store.RoutingRules); n != 0 {
			t.Fatalf("%d stored rules", n)
		}

		// A good one is stored, with the gate's actor, and routes from then on.
		vip := `{"kind": "route", "priority": "10",
            "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
            "then": {"gateways": [{"gateway": "fake"}]}}`
		expectStatus(t, adminRequest(h, http.MethodPut, "/egypay/routing/rules/vip", vip, true).Code, 200, "the vip rule")
		actors, err := db.Table(store.RoutingRules).WhereEq("rule_id", "vip").Select("updated_by").Get[struct {
			UpdatedBy *string `db:"updated_by"`
		}](h.DBContext())
		if err != nil || len(actors) != 1 || actors[0].UpdatedBy == nil || *actors[0].UpdatedBy != "ops" {
			t.Fatalf("stored actor %+v %v", actors, err)
		}
		chosen := egypaytest.Must(h.Payments().Simulate(h.Context, routing.NewContext(gateway.EGPMoney(100000)).WithCountry("DE").WithGroup("vip"))).In(t)
		if chosen.RouteRule == nil || *chosen.RouteRule != "vip" {
			t.Fatalf("route rule %v", chosen.RouteRule)
		}
		expectStatus(t, adminRequest(h, http.MethodPost, "/egypay/routing/validate", "", true).Code, 200, "validate")
	})
}
