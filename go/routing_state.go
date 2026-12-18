package egypay

import (
	"context"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/fees"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

// AdminRequest is what the routing admin gate sees of a request.
type AdminRequest struct {
	// Method is the HTTP method.
	Method string
	// Action is simulate, validate, rules.list or rules.put.
	Action string
	// Tenant is the tenant in the URL ("" for the central application).
	Tenant string
	// Headers are the request headers, names lower-cased.
	Headers map[string]string
}

// Header is a header's value ("" when absent).
func (r AdminRequest) Header(name string) string { return r.Headers[strings.ToLower(name)] }

// AdminGate admits a routing admin request: the actor's name, or false to answer 403.
type AdminGate func(ctx context.Context, request AdminRequest) (string, bool)

// routingState is the manager's routing state: fees, exchange rates, rule sources, settings
// providers and the admin gate.
type routingState struct {
	mu       sync.RWMutex
	fees     *fees.Schedule
	rates    fx.Rates
	sources  []RulesSource
	explicit bool
	settings []settings.Provider
	gate     AdminGate
}

func newRoutingState(config *Config) *routingState {
	state := &routingState{fees: fees.NewSchedule()}
	if config.Routing.Rates != "" {
		if rates, err := fx.ParseStaticRates(config.Routing.Rates); err == nil {
			state.rates = fx.NewRates(rates)
		}
	}
	return state
}

// readRoutingEnv reads the routing rules and FX settings from the environment.
func readRoutingEnv(env func(string) (string, bool), routingConfig *RoutingConfig) {
	readRules := func(text string) {
		set, err := routing.ParseRuleSet([]byte(text))
		if err != nil {
			routingConfig.Rules = nil
			routingConfig.RulesError = err.Error()
			return
		}
		routingConfig.Rules = &set
		routingConfig.RulesError = ""
	}
	if v, ok := env("EGYPAY_ROUTING_RULES"); ok && strings.TrimSpace(v) != "" {
		readRules(v)
	} else if path, ok := env("EGYPAY_ROUTING_RULES_PATH"); ok && strings.TrimSpace(path) != "" {
		text, err := os.ReadFile(strings.TrimSpace(path))
		if err != nil {
			routingConfig.RulesError = "cannot read " + strings.TrimSpace(path) + ": " + err.Error()
		} else {
			readRules(string(text))
		}
	}
	truthy := func(v string) bool {
		switch strings.ToLower(strings.TrimSpace(v)) {
		case "1", "true", "yes", "on":
			return true
		}
		return false
	}
	if v, ok := env("EGYPAY_ROUTING_RULES_TABLE"); ok {
		routingConfig.RulesTable = truthy(v)
	}
	if v, ok := env("EGYPAY_ROUTING_ADMIN_ROUTES"); ok {
		routingConfig.AdminRoutes = truthy(v)
	}
	if v, ok := env("EGYPAY_FX_RATES"); ok {
		routingConfig.Rates = strings.TrimSpace(v)
	}
	if v, ok := env("EGYPAY_FX_ROUNDING"); ok && strings.TrimSpace(v) != "" {
		routingConfig.Fx.Rounding = fx.Rounding(strings.ToLower(strings.TrimSpace(v)))
	}
	if v, ok := env("EGYPAY_FX_MARKUP_BPS"); ok {
		if n, ok := parseUint(v); ok && n <= 1<<32-1 {
			routingConfig.Fx.MarkupBps = uint32(n)
		}
	}
	if v, ok := env("EGYPAY_FX_QUOTE_TTL"); ok {
		if n, ok := parseUint(v); ok {
			routingConfig.Fx.QuoteTTLSeconds = int64(max(n, 60))
		}
	}
}

func parseUint(text string) (uint64, bool) {
	text = strings.TrimSpace(text)
	if text == "" {
		return 0, false
	}
	var n uint64
	for _, c := range text {
		if c < '0' || c > '9' {
			return 0, false
		}
		n = n*10 + uint64(c-'0')
	}
	return n, true
}

// Fees is the fee schedule (gateway costs, commissions, customer surcharges).
func (e *Egypay) Fees() *fees.Schedule {
	e.routing.mu.RLock()
	defer e.routing.mu.RUnlock()
	return e.routing.fees
}

// SetFees replaces the fee schedule.
func (e *Egypay) SetFees(schedule *fees.Schedule) *Egypay {
	if schedule == nil {
		schedule = fees.NewSchedule()
	}
	e.routing.mu.Lock()
	defer e.routing.mu.Unlock()
	e.routing.fees = schedule
	return e
}

// Rates is the exchange-rate source (static rates from EGYPAY_FX_RATES unless replaced).
func (e *Egypay) Rates() fx.Rates {
	e.routing.mu.RLock()
	defer e.routing.mu.RUnlock()
	return e.routing.rates
}

// SetRates replaces the exchange-rate source.
func (e *Egypay) SetRates(source fx.RateSource) *Egypay {
	e.routing.mu.Lock()
	defer e.routing.mu.Unlock()
	e.routing.rates = fx.NewRates(source)
	return e
}

// SetRulesSources replaces where routing rules come from, in order.
func (e *Egypay) SetRulesSources(sources ...RulesSource) *Egypay {
	e.routing.mu.Lock()
	defer e.routing.mu.Unlock()
	e.routing.sources = slices.Clone(sources)
	e.routing.explicit = true
	return e
}

// RulesSources are where routing rules come from: the sources set with SetRulesSources, else
// the configured rules (EGYPAY_ROUTING_RULES), the egypay.routing_rules setting, and the
// payment_routing_rules table when EGYPAY_ROUTING_RULES_TABLE is on.
func (e *Egypay) RulesSources() []RulesSource {
	e.routing.mu.RLock()
	defer e.routing.mu.RUnlock()
	if e.routing.explicit {
		return slices.Clone(e.routing.sources)
	}
	var out []RulesSource
	config := e.config.Routing
	if config.Rules != nil || config.RulesError != "" {
		out = append(out, ConfigRulesFrom(config))
	}
	out = append(out, &SettingsRules{egypay: e})
	if config.RulesTable {
		out = append(out, DatabaseRules{})
	}
	return out
}

// SetRoutingAdminGate installs the gate of the routing admin routes (without one they answer
// 403).
func (e *Egypay) SetRoutingAdminGate(gate AdminGate) *Egypay {
	e.routing.mu.Lock()
	defer e.routing.mu.Unlock()
	e.routing.gate = gate
	return e
}

func (e *Egypay) routingAdminGate() AdminGate {
	e.routing.mu.RLock()
	defer e.routing.mu.RUnlock()
	return e.routing.gate
}

// withOwnerSettings applies owner's egypay settings (per-gateway availability options) to a
// resolved driver.
func (e *Egypay) withOwnerSettings(ctx context.Context, owner gateway.Owner, driver *Driver) (*Driver, error) {
	s, err := e.OwnerSettings(ctx, owner)
	if err != nil {
		return nil, err
	}
	if s == nil {
		return driver, nil
	}
	config := driver.config.Clone()
	s.Apply(config)
	out := *driver
	out.config = config
	return &out, nil
}

func headerMap(header http.Header) map[string]string {
	out := make(map[string]string, len(header))
	for name, values := range header {
		if len(values) > 0 {
			out[strings.ToLower(name)] = values[0]
		}
	}
	return out
}
