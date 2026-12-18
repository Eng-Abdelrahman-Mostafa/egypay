package gateway

import "strings"

// Scope names whose payments an operation works on: the current owner, the central account, or
// a tenant.
type Scope struct {
	kind   string
	tenant string
}

// The scopes.
var (
	ScopeCurrent = Scope{kind: "current"}
	ScopeCentral = Scope{kind: "central"}
)

// TenantScope is tenant id's scope.
func TenantScope(id string) Scope { return Scope{kind: "tenant", tenant: id} }

// ParseScope parses current (or blank), central or tenant:<id>.
func ParseScope(value string) (Scope, error) {
	switch v := strings.TrimSpace(value); v {
	case "central":
		return ScopeCentral, nil
	case "current", "":
		return ScopeCurrent, nil
	default:
		if id, ok := strings.CutPrefix(v, "tenant:"); ok && strings.TrimSpace(id) != "" {
			return TenantScope(strings.TrimSpace(id)), nil
		}
		return Scope{}, ErrConfig("unknown scope `%s` (central, current or tenant:<id>)", v)
	}
}

// IsCurrent reports the current scope.
func (s Scope) IsCurrent() bool { return s.kind == "current" || s.kind == "" }

// IsCentral reports the central scope.
func (s Scope) IsCentral() bool { return s.kind == "central" }

// Tenant is the tenant id of a tenant scope.
func (s Scope) Tenant() (string, bool) { return s.tenant, s.kind == "tenant" }

// String is current, central or tenant:<id>.
func (s Scope) String() string {
	if s.kind == "tenant" {
		return "tenant:" + s.tenant
	}
	if s.kind == "" {
		return "current"
	}
	return s.kind
}

// Owner is who a payment row belongs to: the central account ("") or a tenant (its id).
type Owner string

// CentralOwner is the central account.
const CentralOwner Owner = ""

// Key is what tenant_id stores: "" for central, the tenant id otherwise.
func (o Owner) Key() string { return string(o) }

// IsCentral reports the central owner.
func (o Owner) IsCentral() bool { return o == "" }
