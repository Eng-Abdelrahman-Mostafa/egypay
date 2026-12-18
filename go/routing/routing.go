// Package routing decides which gateways may take a checkout, in which order, and when a failure
// may move on to the next one.
//
// A rule set (RuleSet) of route and constrain rules, layered from central and tenant sources
// (Merge), is evaluated against a checkout's RoutingContext: PlanFor matches the rules (what is
// snapshotted on an intent), and Refilter turns the plan plus the facts of the moment
// (GatewayFacts: configured, enabled, circuit state, methods, currencies, limits, rates) into a
// Decision: the ordered candidates, what was dropped and why, and a trace. Evaluate does both.
// Validate and ValidateJSON report the error and warning codes shared with the other ports.
//
// # Failover
//
// A routed checkout tries the candidates in order. After a failure it moves on only when the
// failure proves the provider holds no payment (gateway.Error.AllowsFailover): the gateway was
// unavailable, the request never left (connection refused, DNS), or the provider explicitly
// refused it (4xx other than 408/409). A timeout, a server error, an unreadable answer or a
// connection that broke after sending stops routing: the attempt stays pending and
// reconciliation asks the provider later, because paying twice is worse than not paying.
package routing

// Route is the gateways a routed checkout tries, primary first.
//
//	route := routing.NewRoute("paymob").Then("kashier").Then("fawry")
//	route.Gateways() // [paymob kashier fawry]
type Route struct {
	gateways []string
}

// NewRoute is a route through gateways, in order (duplicates and empty names dropped).
func NewRoute(gateways ...string) Route {
	r := Route{}
	for _, g := range gateways {
		r = r.Then(g)
	}
	return r
}

// Then adds a fallback (ignored when empty or already on the route).
func (r Route) Then(gatewayName string) Route {
	if gatewayName == "" || contains(r.gateways, gatewayName) {
		return r
	}
	r.gateways = append(append([]string{}, r.gateways...), gatewayName)
	return r
}

// Gateways are the gateways, primary first.
func (r Route) Gateways() []string { return append([]string{}, r.gateways...) }

// IsEmpty reports whether the route names no gateway.
func (r Route) IsEmpty() bool { return len(r.gateways) == 0 }

// SkippedGateway is an attempt that failed without reaching the provider, so routing moved on.
type SkippedGateway struct {
	// Gateway is the gateway.
	Gateway string `json:"gateway"`
	// Reason is why it was skipped (unavailable, refused, unreachable).
	Reason string `json:"reason"`
	// Reference is the attempt's reference, when an attempt was stored.
	Reference *string `json:"reference"`
}
