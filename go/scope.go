package egypay

import (
	"context"
	"fmt"
	"strconv"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Scope picks whose records a call works on: the current owner, the central application, or a
// tenant. See gateway.Scope.
type Scope = gateway.Scope

// Owner is a record's owner: "" for the central application, else the tenant's id.
type Owner = gateway.Owner

// The scopes.
var (
	ScopeCurrent = gateway.ScopeCurrent
	ScopeCentral = gateway.ScopeCentral
)

// TenantScope is tenant id's records.
func TenantScope(id string) Scope { return gateway.TenantScope(id) }

type tenantKey struct{}

// WithTenant is ctx running as tenant id ("" leaves every tenant: central).
func WithTenant(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, tenantKey{}, id)
}

// CurrentTenant is the tenant ctx runs as.
func CurrentTenant(ctx context.Context) (string, bool) {
	id, ok := ctx.Value(tenantKey{}).(string)
	return id, ok && id != ""
}

// CurrentOwner is the owner ctx runs as.
func CurrentOwner(ctx context.Context) gateway.Owner {
	id, _ := CurrentTenant(ctx)
	return gateway.Owner(id)
}

// OwnerOf is the owner a scope stands for in ctx.
func OwnerOf(ctx context.Context, scope Scope) gateway.Owner {
	switch {
	case scope.IsCentral():
		return gateway.CentralOwner
	case !scope.IsCurrent():
		id, _ := scope.Tenant()
		return gateway.Owner(id)
	}
	return CurrentOwner(ctx)
}

// TenantResolver is what egypay needs from a tenancy implementation: each tenant's egypay data
// (the map stored under the tenant's "egypay" key: {"default": …, "drivers": {name: {…}}}) and
// every tenant's id. Keep the implementation small: egypay depends on no tenancy package.
type TenantResolver interface {
	// Tenant is tenant id's egypay data; found is false when there is no such tenant (data is
	// nil when the tenant has no egypay data).
	Tenant(ctx context.Context, id string) (data map[string]any, found bool, err error)
	// Tenants are every tenant's id (for commands that run per tenant).
	Tenants(ctx context.Context) ([]string, error)
}

// StaticTenants is an in-memory TenantResolver: tenant id → its egypay data.
type StaticTenants map[string]map[string]any

// Tenant implements TenantResolver.
func (s StaticTenants) Tenant(_ context.Context, id string) (map[string]any, bool, error) {
	data, ok := s[id]
	return data, ok, nil
}

// Tenants implements TenantResolver.
func (s StaticTenants) Tenants(context.Context) ([]string, error) {
	out := make([]string, 0, len(s))
	for id := range s {
		out = append(out, id)
	}
	return out, nil
}

// CredentialsResolver resolves one owner's config of a gateway.
type CredentialsResolver interface {
	Resolve(ctx context.Context, owner gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error)
}

// CredentialsFunc adapts a function to CredentialsResolver.
type CredentialsFunc func(ctx context.Context, owner gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error)

// Resolve implements CredentialsResolver.
func (f CredentialsFunc) Resolve(ctx context.Context, owner gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error) {
	return f(ctx, owner, name, base)
}

// ConfigCredentials resolves every owner to the configured gateway (one merchant account).
type ConfigCredentials struct{}

// Resolve implements CredentialsResolver.
func (ConfigCredentials) Resolve(_ context.Context, _ gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error) {
	return base.Driver(name), nil
}

// TenantCredentials reads each tenant's own merchant accounts from its egypay data (the central
// config outside a tenant). A tenant without settings for a gateway has the gateway unconfigured:
// it never silently uses the central account, so a webhook signed with the central secret can't
// settle a tenant's payment. Set Fallback when tenants share the central account.
type TenantCredentials struct {
	Tenants  TenantResolver
	Fallback bool
}

// Resolve implements CredentialsResolver.
func (t TenantCredentials) Resolve(ctx context.Context, owner gateway.Owner, name string, base *Config) (*gateway.DriverConfig, error) {
	if owner.IsCentral() || t.Tenants == nil {
		return base.Driver(name), nil
	}
	data, found, err := t.Tenants.Tenant(ctx, owner.Key())
	if err != nil {
		return nil, gateway.ErrFramework("%v", err)
	}
	if !found {
		return nil, gateway.ErrNotFound("tenant `" + owner.Key() + "`")
	}
	var settings map[string]any
	if driversData, ok := data["drivers"].(map[string]any); ok {
		settings, _ = driversData[name].(map[string]any)
	}
	central := base.Driver(name)
	if settings == nil {
		if t.Fallback {
			return central, nil
		}
		return gateway.NewDriverConfig(central.Driver).Named(name).WithMode(base.Mode), nil
	}
	config := gateway.NewDriverConfig(central.Driver).Named(name).WithMode(base.Mode)
	if t.Fallback {
		config = central
	}
	return MergeTenantSettings(config, settings)
}

// MergeTenantSettings merges a tenant's settings for one gateway onto base: "driver" and
// "mode" are recognised, the keys the driver declares as secrets become credentials, everything
// else an option.
func MergeTenantSettings(base *gateway.DriverConfig, settings map[string]any) (*gateway.DriverConfig, error) {
	if driver, ok := settings["driver"].(string); ok && driver != "" {
		base.Driver = driver
	}
	keys := driverConfigKeys(base.Driver)
	for key, value := range settings {
		var text string
		switch v := value.(type) {
		case nil:
			continue
		case string:
			text = v
		case bool:
			text = strconv.FormatBool(v)
		case float64, int, int64, fmt.Stringer:
			text = fmt.Sprint(v)
		default:
			return nil, gateway.ErrConfig("tenant setting `%s` must be a scalar", key)
		}
		switch {
		case key == "driver":
		case key == "mode":
			mode, err := gateway.ParseMode(text)
			if err != nil {
				return nil, err
			}
			base.Mode = mode
		case contains(keys.Secrets, key):
			base.Credential(key, text)
		default:
			base.Option(key, text)
		}
	}
	return base, nil
}

func contains(list []string, value string) bool {
	for _, v := range list {
		if v == value {
			return true
		}
	}
	return false
}
