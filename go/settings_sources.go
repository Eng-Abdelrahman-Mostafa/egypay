package egypay

import (
	"context"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
)

// EnvSettings reads setting values from environment variables: EGYPAY__CURRENCY=SAR for the
// central application, EGYPAY__TENANT_7__CURRENCY=SAR for tenant 7 (group uppercased, double
// underscores, the setting name lowercased). A value that parses as JSON is used as JSON (true,
// 15, ["a"]), anything else as a string. EGYPAY__LOCKED__MODE sets a locked central value.
//
// The single-underscore EGYPAY_* variables stay the configuration layer.
type EnvSettings struct {
	vars map[string]string
}

// NewEnvSettings reads the process environment on every lookup.
func NewEnvSettings() *EnvSettings { return &EnvSettings{} }

// EnvSettingsFrom reads these variables instead of the process environment (tests, dotenv maps).
func EnvSettingsFrom(vars map[string]string) *EnvSettings {
	copied := make(map[string]string, len(vars))
	for k, v := range vars {
		copied[k] = v
	}
	return &EnvSettings{vars: copied}
}

func (s *EnvSettings) environment() map[string]string {
	if s.vars != nil {
		return s.vars
	}
	vars := map[string]string{}
	for _, kv := range os.Environ() {
		if k, v, ok := strings.Cut(kv, "="); ok {
			vars[k] = v
		}
	}
	return vars
}

func envSettingValue(raw string) any {
	var v any
	if err := gateway.UnmarshalJSON([]byte(raw), &v); err == nil {
		return v
	}
	return raw
}

// Load implements settings.Provider.
func (s *EnvSettings) Load(_ context.Context, owner gateway.Owner, group string) (settings.Values, error) {
	prefix := strings.ToUpper(group) + "__"
	values := settings.Values{}
	for key, raw := range s.environment() {
		rest, ok := strings.CutPrefix(key, prefix)
		if !ok {
			continue
		}
		if owner.IsCentral() {
			if name, ok := strings.CutPrefix(rest, "LOCKED__"); ok {
				values[strings.ToLower(name)] = settings.Value{Value: envSettingValue(raw), Locked: true}
			} else if !strings.HasPrefix(rest, "TENANT_") {
				name := strings.ToLower(rest)
				if _, taken := values[name]; !taken {
					values[name] = settings.Value{Value: envSettingValue(raw)}
				}
			}
			continue
		}
		tenantPrefix := "TENANT_" + strings.ToUpper(owner.Key()) + "__"
		if name, ok := strings.CutPrefix(rest, tenantPrefix); ok {
			values[strings.ToLower(name)] = settings.Value{Value: envSettingValue(raw)}
		}
	}
	return values, nil
}

// TenantDataSettings reads a tenant's values from its own record: the egypay data the
// TenantResolver returns for it. Central lookups, and groups other than egypay's, get nothing.
// It is the provider an application gets when tenancy is on and it registers none.
type TenantDataSettings struct {
	egypay *Egypay
}

// NewTenantDataSettings reads tenant data through e's TenantResolver.
func NewTenantDataSettings(e *Egypay) *TenantDataSettings { return &TenantDataSettings{egypay: e} }

// Load implements settings.Provider.
func (s *TenantDataSettings) Load(ctx context.Context, owner gateway.Owner, group string) (settings.Values, error) {
	values := settings.Values{}
	if owner.IsCentral() || group != SettingsGroup {
		return values, nil
	}
	tenants := s.egypay.Tenancy()
	if tenants == nil {
		return values, nil
	}
	data, found, err := tenants.Tenant(ctx, owner.Key())
	if err != nil {
		return nil, gateway.ErrFramework("%s", err)
	}
	if !found {
		return values, nil
	}
	for name, value := range data {
		values[name] = settings.Value{Value: value}
	}
	return values, nil
}

// CachedSettings wraps a provider with a per-owner, per-group cache that lives for a TTL
// (60 seconds unless set).
type CachedSettings struct {
	inner   settings.Provider
	ttl     time.Duration
	mu      sync.Mutex
	entries map[[2]string]cachedValues
}

type cachedValues struct {
	at     time.Time
	values settings.Values
}

// NewCachedSettings caches inner's answers for 60 seconds.
func NewCachedSettings(inner settings.Provider) *CachedSettings {
	return &CachedSettings{inner: inner, ttl: time.Minute, entries: map[[2]string]cachedValues{}}
}

// TTL sets how long an answer is reused.
func (c *CachedSettings) TTL(ttl time.Duration) *CachedSettings {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.ttl = ttl
	return c
}

// ForgetAll drops every cached answer (call after changing stored values).
func (c *CachedSettings) ForgetAll() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.entries = map[[2]string]cachedValues{}
}

// Forget drops the cached answers of owner.
func (c *CachedSettings) Forget(owner gateway.Owner) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for key := range c.entries {
		if key[0] == owner.Key() {
			delete(c.entries, key)
		}
	}
}

// Load implements settings.Provider.
func (c *CachedSettings) Load(ctx context.Context, owner gateway.Owner, group string) (settings.Values, error) {
	key := [2]string{owner.Key(), group}
	c.mu.Lock()
	entry, ok := c.entries[key]
	ttl := c.ttl
	c.mu.Unlock()
	if ok && time.Since(entry.at) < ttl {
		return cloneValues(entry.values), nil
	}
	values, err := c.inner.Load(ctx, owner, group)
	if err != nil {
		return nil, err
	}
	c.mu.Lock()
	c.entries[key] = cachedValues{at: time.Now(), values: cloneValues(values)}
	c.mu.Unlock()
	return values, nil
}

func cloneValues(values settings.Values) settings.Values {
	out := make(settings.Values, len(values))
	for k, v := range values {
		out[k] = v
	}
	return out
}
