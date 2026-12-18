package routing

import (
	"encoding/json"
	"reflect"
	"testing"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

func TestRoutesKeepOrderAndDropDuplicates(t *testing.T) {
	route := NewRoute("a", "b").Then("a").Then("c").Then("")
	if got := route.Gateways(); !reflect.DeepEqual(got, []string{"a", "b", "c"}) {
		t.Fatalf("got %v", got)
	}
	if !(Route{}).IsEmpty() {
		t.Fatal("empty route")
	}
}

// A stored plan reads back with its absent and empty sets kept apart.
func TestPlanRoundTripKeepsEmptySets(t *testing.T) {
	set, err := NewRuleSetBuilder().
		Constrain("a", func(b *RuleBuilder) { b.AllowOnly("paymob").Methods("card") }).
		Constrain("b", func(b *RuleBuilder) { b.AllowOnly("fawry").Methods("wallet").Currency("USD") }).
		Route("r", func(b *RuleBuilder) { b.Gateway(NewRouteEntry("paymob").WithCurrency("base")) }).
		Build()
	if err != nil {
		t.Fatal(err)
	}
	set.Rules[0].Rule.Then.Surcharge = []SurchargeSpec{}
	context := NewContext(gateway.EGPMoney(100_00))
	plan := PlanFor(Single(set), context, time.Date(2026, 12, 18, 12, 0, 0, 0, time.UTC), EvaluateOptions{})
	if plan.AllowOnly == nil || len(plan.AllowOnly) != 0 || plan.AllowMethods == nil || len(plan.AllowMethods) != 0 {
		t.Fatalf("intersections: %#v %#v", plan.AllowOnly, plan.AllowMethods)
	}
	data, err := json.Marshal(plan)
	if err != nil {
		t.Fatal(err)
	}
	var back Plan
	if err := json.Unmarshal(data, &back); err != nil {
		t.Fatal(err)
	}
	if back.AllowOnly == nil || back.AllowMethods == nil || back.Surcharge == nil || len(back.Surcharge) != 0 {
		t.Fatalf("lost empty sets: %s", data)
	}
	if back.ForcedCurrency == nil || back.ForcedCurrency.Choice != "USD" || back.ForcedCurrency.Rule != "b" {
		t.Fatalf("forced currency: %s", data)
	}
	if back.Route.Rule == nil || back.Route.Rule.ID != "r" || *back.Route.Rule.Gateways[0].Currency != CurrencyBase {
		t.Fatalf("route: %s", data)
	}
	if again, _ := json.Marshal(back); string(again) != string(data) {
		t.Fatalf("not stable:\n%s\n%s", data, again)
	}
	decision := Refilter(back, context, GatewayFacts{Gateways: map[string]GatewayFact{
		"paymob": {Configured: true, Enabled: true}}})
	if decision.Error == nil || len(decision.Dropped) != 1 || *decision.Dropped[0].Reason != "not_in_allow_only" {
		t.Fatalf("decision: %+v", decision)
	}
}

func TestStrictParsing(t *testing.T) {
	for _, text := range []string{
		`{"version":"1","rules":[{"id":"r","kind":"route","then":{"gateways":[{"gateway":"p"}]},"extra":1}]}`,
		`{"version":"1","rules":[{"id":"r","kind":"routes","then":{"gateways":[{"gateway":"p"}]}}]}`,
		`{"version":"1","rules":[{"id":"r","kind":"route","then":{"gateways":[{"gateway":"p","currency":"EURO"}]}}]}`,
		`{"version":"1","rules":[{"id":"r","kind":"route","priority":"x","then":{"gateways":[{"gateway":"p"}]}}]}`,
		`{"version":"1","rules":[{"id":"r","kind":"route","then":{"gateways":[{"gateway":"p"}]},"when":{"all":[],"x":1}}]}`,
		`{"version":"1"}`,
	} {
		if _, err := ParseRuleSet([]byte(text)); err == nil {
			t.Errorf("accepted %s", text)
		}
	}
	set, err := ParseRuleSet([]byte(`{"version":"1","rules":[{"id":"x","enabled":false}]}`))
	if err != nil || set.Rules[0].Patch == nil || set.Rules[0].Patch.Enabled {
		t.Fatalf("patch: %+v %v", set, err)
	}
}

func TestTimeWindow(t *testing.T) {
	from, to, tz := "22:00", "06:00", "UTC"
	leaf := Leaf{Attr: "now", Op: OpTime, From: &from, To: &to, TZ: &tz, Days: []string{"thu"}}
	// Friday 02:30 belongs to Thursday's window.
	if !timeMatches(leaf, time.Date(2026, 12, 18, 2, 30, 0, 0, time.UTC)) {
		t.Fatal("window spanning midnight")
	}
	if timeMatches(leaf, time.Date(2026, 12, 18, 22, 30, 0, 0, time.UTC)) {
		t.Fatal("Friday evening is not listed")
	}
	if IsTimeZone("Local") || IsTimeZone("") || !IsTimeZone("Africa/Cairo") {
		t.Fatal("zones")
	}
}

// Each rule type reads back what it writes on its own, and rejects unknown fields.
func TestStandaloneRoundTrips(t *testing.T) {
	cases := []struct {
		text string
		into func() any
	}{
		{`{"allow_only":["paymob"],"country_sensitive":true,"currency":"usd","deny_methods":["wallet"],"markup_bps":"150"}`, func() any { return &Action{} }},
		{`{"currency":"EGP","minor":"100"}`, func() any { return &MoneySpec{} }},
		{`{"bps":"250","fixed":{"currency":"EGP","minor":"300"},"name":"fee"}`, func() any { return &SurchargeSpec{} }},
		{`{"attr":"amount","max":{"currency":"EGP","minor":"500"},"min":{"currency":"EGP","minor":"100"},"op":"between"}`, func() any { return &Leaf{} }},
		{`{"enabled":false,"id":"x"}`, func() any { return &RulePatch{} }},
	}
	for _, c := range cases {
		target := c.into()
		if err := json.Unmarshal([]byte(c.text), target); err != nil {
			t.Fatalf("%s: %v", c.text, err)
		}
		first, err := json.Marshal(target)
		if err != nil {
			t.Fatal(err)
		}
		again := c.into()
		if err := json.Unmarshal(first, again); err != nil {
			t.Fatalf("%s: %v", first, err)
		}
		if second, _ := json.Marshal(again); string(second) != string(first) {
			t.Fatalf("not stable:\n%s\n%s", first, second)
		}
		var extra map[string]any
		_ = json.Unmarshal([]byte(c.text), &extra)
		extra["unknown"] = "x"
		data, _ := json.Marshal(extra)
		if err := json.Unmarshal(data, c.into()); err == nil {
			t.Errorf("accepted an unknown field: %s", data)
		}
	}
	var action Action
	_ = json.Unmarshal([]byte(cases[0].text), &action)
	if *action.Currency != "USD" || !action.CountrySensitive || action.AllowOnly[0] != "paymob" {
		t.Fatalf("action: %+v", action)
	}
	if _, ok := NormalizeCountry("ıt"); ok {
		t.Fatal("non-ASCII letters never fold into a code")
	}
}
