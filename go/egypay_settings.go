package egypay

import (
	"context"
	"encoding/json"
	"fmt"
	"slices"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

// SettingsGroup is egypay's own settings group: default, route, mode and gateways.
const SettingsGroup = "egypay"

// SetSettingsProviders sets where per-owner settings come from (the settings table, code…),
// in order: a later provider wins over an earlier one. Without any, the configuration stands.
func (e *Egypay) SetSettingsProviders(providers ...settings.Provider) *Egypay {
	e.routing.mu.Lock()
	defer e.routing.mu.Unlock()
	e.routing.settings = slices.Clone(providers)
	return e
}

// SettingsProviders are the registered settings providers. An application that registers none
// gets the defaults: with tenancy, each tenant's own data (TenantDataSettings); nothing otherwise.
func (e *Egypay) SettingsProviders() []settings.Provider {
	e.routing.mu.RLock()
	providers := slices.Clone(e.routing.settings)
	e.routing.mu.RUnlock()
	if len(providers) == 0 && e.Tenancy() != nil {
		providers = []settings.Provider{NewTenantDataSettings(e)}
	}
	return providers
}

// ResolveSettings merges the values of group for owner over every provider: central values
// first, then (for a tenant) the tenant's values except keys a central value locked.
func ResolveSettings(ctx context.Context, providers []settings.Provider, owner gateway.Owner, group string) (map[string]any, error) {
	merged := map[string]any{}
	locked := map[string]bool{}
	for _, provider := range providers {
		values, err := provider.Load(ctx, gateway.Owner(""), group)
		if err != nil {
			return nil, err
		}
		for name, value := range values {
			if value.Locked {
				locked[name] = true
			}
			merged[name] = value.Value
		}
	}
	if !owner.IsCentral() {
		for _, provider := range providers {
			values, err := provider.Load(ctx, owner, group)
			if err != nil {
				return nil, err
			}
			for name, value := range values {
				if locked[name] {
					continue
				}
				merged[name] = value.Value
			}
		}
	}
	return merged, nil
}

// SettingValues are every provider's own stored value of one setting for owner (not merged, no
// central fallback), in provider order.
func SettingValues(ctx context.Context, providers []settings.Provider, owner gateway.Owner, group, name string) ([]settings.Value, error) {
	var out []settings.Value
	for _, provider := range providers {
		values, err := provider.Load(ctx, owner, group)
		if err != nil {
			return nil, err
		}
		if value, ok := values[name]; ok {
			out = append(out, value)
		}
	}
	return out, nil
}

// Settings are egypay's settings for one owner: the default gateway, the routing order, the
// mode and per-gateway options, layered over the configuration.
type Settings struct {
	Owner   gateway.Owner
	Default string
	Route   []string
	Mode    gateway.Mode
	// Gateways are per-gateway options (enabled, methods, …) as strings, merged over the
	// configuration's.
	Gateways map[string]map[string]string
}

func settingScalar(value any) (string, bool) {
	switch v := value.(type) {
	case string:
		return v, true
	case json.Number:
		return v.String(), true
	case float64:
		return strconv.FormatFloat(v, 'f', -1, 64), true
	case int:
		return strconv.Itoa(v), true
	case int64:
		return strconv.FormatInt(v, 10), true
	case bool:
		return strconv.FormatBool(v), true
	case []any:
		parts := []string{}
		for _, item := range v {
			if text, ok := settingScalar(item); ok {
				parts = append(parts, text)
			}
		}
		return strings.Join(parts, ","), true
	}
	return "", false
}

// SettingsFromMap builds an owner's settings from merged values over base.
func SettingsFromMap(owner gateway.Owner, base *Config, merged map[string]any) (*Settings, error) {
	out := &Settings{Owner: owner, Default: base.Default, Route: slices.Clone(base.Routing.Route), Mode: base.Mode,
		Gateways: map[string]map[string]string{}}
	for name, driver := range base.Drivers {
		options := map[string]string{}
		for k, v := range driver.Options {
			options[k] = v
		}
		out.Gateways[name] = options
	}
	if name, ok := merged["default"].(string); ok {
		out.Default = name
	}
	switch route := merged["route"].(type) {
	case nil:
	case []any:
		out.Route = []string{}
		for _, item := range route {
			if name, ok := item.(string); ok {
				out.Route = append(out.Route, name)
			}
		}
	case string:
		out.Route = gateway.List(route)
	default:
		return nil, gateway.ErrConfig("setting `egypay.route` must be a list")
	}
	if text, ok := merged["mode"].(string); ok {
		mode, err := gateway.ParseMode(text)
		if err != nil {
			return nil, err
		}
		out.Mode = mode
	}
	switch gateways := merged["gateways"].(type) {
	case nil:
	case map[string]any:
		for name, options := range gateways {
			object, ok := options.(map[string]any)
			if !ok {
				return nil, gateway.ErrConfig("%s", fmt.Sprintf("setting `egypay.gateways.%s` must be an object", name))
			}
			entry := out.Gateways[name]
			if entry == nil {
				entry = map[string]string{}
				out.Gateways[name] = entry
			}
			for key, value := range object {
				if text, ok := settingScalar(value); ok {
					entry[key] = text
				}
			}
		}
	default:
		return nil, gateway.ErrConfig("setting `egypay.gateways` must be an object")
	}
	return out, nil
}

// RouteOrder is the routing order: route, else the default gateway alone.
func (s *Settings) RouteOrder() routing.Route {
	if len(s.Route) == 0 {
		return routing.NewRoute(s.Default)
	}
	return routing.NewRoute(s.Route...)
}

// Apply applies the owner's per-gateway options to a resolved driver config (availability and
// display only; credentials are untouched).
func (s *Settings) Apply(config *gateway.DriverConfig) {
	for key, value := range s.Gateways[config.Name] {
		if slices.Contains(gateway.CommonOptions, key) {
			config.Option(key, value)
		}
	}
}

// OwnerSettings are owner's egypay settings, nil when no settings provider is registered.
func (e *Egypay) OwnerSettings(ctx context.Context, owner gateway.Owner) (*Settings, error) {
	providers := e.SettingsProviders()
	if len(providers) == 0 {
		return nil, nil
	}
	merged, err := ResolveSettings(e.Bind(ctx), providers, owner, SettingsGroup)
	if err != nil {
		return nil, err
	}
	return SettingsFromMap(owner, e.config, merged)
}
