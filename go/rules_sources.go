package egypay

import (
	"context"
	"strings"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// RulesSource is where routing rules come from: code, the configuration, settings, the
// payment_routing_rules table. Rules returns the layers it holds for owner (the central
// application, or one tenant's own).
type RulesSource interface {
	Rules(ctx context.Context, owner gateway.Owner) ([]routing.RuleLayer, error)
	// Name is code, config, settings or database.
	Name() string
	// UsesStorage: Rules reads egypay's own tables, so it runs with the owner's storage bound.
	UsesStorage() bool
}

func layerFor(owner gateway.Owner, source string, rules routing.RuleSet) routing.RuleLayer {
	if owner.IsCentral() {
		return routing.CentralLayer(source, rules)
	}
	return routing.TenantLayer(source, rules)
}

// StaticRules are rules set in code: central (optionally locked) and per tenant.
type StaticRules struct {
	central       *routing.RuleSet
	centralLocked bool
	tenants       []staticTenantRules
}

type staticTenantRules struct {
	tenant string
	rules  routing.RuleSet
}

// NewStaticRules is a source with no rules.
func NewStaticRules() *StaticRules { return &StaticRules{} }

// Central sets the central rules.
func (s *StaticRules) Central(rules routing.RuleSet) *StaticRules {
	s.central, s.centralLocked = &rules, false
	return s
}

// CentralLocked sets the central rules, every one locked.
func (s *StaticRules) CentralLocked(rules routing.RuleSet) *StaticRules {
	s.central, s.centralLocked = &rules, true
	return s
}

// Tenant adds a tenant's rules.
func (s *StaticRules) Tenant(tenant string, rules routing.RuleSet) *StaticRules {
	s.tenants = append(s.tenants, staticTenantRules{tenant: tenant, rules: rules})
	return s
}

// Rules implements RulesSource.
func (s *StaticRules) Rules(_ context.Context, owner gateway.Owner) ([]routing.RuleLayer, error) {
	var out []routing.RuleLayer
	if owner.IsCentral() {
		if s.central != nil {
			layer := routing.CentralLayer("code", *s.central)
			if s.centralLocked {
				layer = layer.WithLock()
			}
			out = append(out, layer)
		}
		return out, nil
	}
	for _, t := range s.tenants {
		if t.tenant == owner.Key() {
			out = append(out, routing.TenantLayer("code", t.rules))
		}
	}
	return out, nil
}

// Name implements RulesSource.
func (*StaticRules) Name() string { return "code" }

// UsesStorage implements RulesSource.
func (*StaticRules) UsesStorage() bool { return false }

// ConfigRules are the central rules of the configuration (EGYPAY_ROUTING_RULES or
// EGYPAY_ROUTING_RULES_PATH). Rules that could not be read fail every routing decision with
// `config` until fixed.
type ConfigRules struct {
	rules *routing.RuleSet
	err   string
}

// NewConfigRules is a source holding rules (nil: none).
func NewConfigRules(rules *routing.RuleSet) *ConfigRules { return &ConfigRules{rules: rules} }

// ConfigRulesFrom is the source of the routing configuration.
func ConfigRulesFrom(config RoutingConfig) *ConfigRules {
	return &ConfigRules{rules: config.Rules, err: config.RulesError}
}

// Rules implements RulesSource.
func (c *ConfigRules) Rules(_ context.Context, owner gateway.Owner) ([]routing.RuleLayer, error) {
	if c.err != "" {
		return nil, gateway.ErrConfig("routing rules: %s", c.err)
	}
	if c.rules != nil && owner.IsCentral() {
		return []routing.RuleLayer{routing.CentralLayer("config", *c.rules)}, nil
	}
	return nil, nil
}

// Name implements RulesSource.
func (*ConfigRules) Name() string { return "config" }

// UsesStorage implements RulesSource.
func (*ConfigRules) UsesStorage() bool { return false }

// SettingsRules are the rules in the egypay.routing_rules setting of every settings provider
// (a central value stored locked locks its rules).
type SettingsRules struct {
	egypay *Egypay
}

// NewSettingsRules reads the settings providers registered on e.
func NewSettingsRules(e *Egypay) *SettingsRules { return &SettingsRules{egypay: e} }

func parseRulesDocument(value any) (*routing.RuleSet, error) {
	switch v := value.(type) {
	case nil:
		return nil, nil
	case string:
		if strings.TrimSpace(v) == "" {
			return nil, nil
		}
		set, err := routing.ParseRuleSet([]byte(v))
		if err != nil {
			return nil, err
		}
		return &set, nil
	default:
		set, err := routing.RuleSetFromValue(v)
		if err != nil {
			return nil, gateway.ErrConfig("invalid routing rules: %v", err)
		}
		return &set, nil
	}
}

// Rules implements RulesSource.
func (s *SettingsRules) Rules(ctx context.Context, owner gateway.Owner) ([]routing.RuleLayer, error) {
	if s.egypay == nil {
		return nil, nil
	}
	providers := s.egypay.SettingsProviders()
	if len(providers) == 0 {
		return nil, nil
	}
	values, err := SettingValues(s.egypay.Bind(ctx), providers, owner, SettingsGroup, "routing_rules")
	if err != nil {
		return nil, err
	}
	var out []routing.RuleLayer
	for _, value := range values {
		rules, err := parseRulesDocument(value.Value)
		if err != nil {
			return nil, err
		}
		if rules == nil {
			continue
		}
		layer := layerFor(owner, "settings", *rules)
		layer.Locked = value.Locked && owner.IsCentral()
		out = append(out, layer)
	}
	return out, nil
}

// Name implements RulesSource.
func (*SettingsRules) Name() string { return "settings" }

// UsesStorage implements RulesSource.
func (*SettingsRules) UsesStorage() bool { return false }

// DatabaseRules are the rules in the payment_routing_rules table, one row per rule (in the
// owner's storage).
type DatabaseRules struct{}

type ruleRow struct {
	RuleID   string `db:"rule_id"`
	Priority int64  `db:"priority"`
	Enabled  bool   `db:"enabled"`
	Locked   bool   `db:"locked"`
	Body     string `db:"body"`
}

func ruleEntryFrom(value any) (routing.RuleEntry, error) {
	set, err := routing.RuleSetFromValue(map[string]any{"version": "1", "rules": []any{value}})
	if err != nil {
		return routing.RuleEntry{}, err
	}
	if len(set.Rules) != 1 {
		return routing.RuleEntry{}, gateway.ErrInvalidRequest("a rule is required")
	}
	return set.Rules[0], nil
}

// Rules implements RulesSource.
func (DatabaseRules) Rules(ctx context.Context, owner gateway.Owner) ([]routing.RuleLayer, error) {
	rows, err := db.Table(store.RoutingRules).WhereEq("tenant_id", owner.Key()).
		OrderBy("position").OrderBy("id").Get[ruleRow](ctx)
	if err != nil {
		return nil, store.Wrap(err)
	}
	if len(rows) == 0 {
		return nil, nil
	}
	set := routing.NewRuleSet()
	for _, row := range rows {
		value, err := gateway.DecodeJSON([]byte(row.Body))
		if err != nil {
			return nil, gateway.ErrConfig("stored routing rule `%s`: %v", row.RuleID, err)
		}
		entry, err := ruleEntryFrom(value)
		if err != nil {
			return nil, gateway.ErrConfig("stored routing rule `%s`: %v", row.RuleID, err)
		}
		switch {
		case entry.Rule != nil:
			entry.Rule.ID = row.RuleID
			entry.Rule.Priority = row.Priority
			entry.Rule.Enabled = row.Enabled
			entry.Rule.Locked = row.Locked && owner.IsCentral()
			if err := entry.Rule.CheckShape(); err != nil {
				return nil, err
			}
		case entry.Patch != nil:
			entry.Patch.ID = row.RuleID
			entry.Patch.Enabled = row.Enabled
		}
		set.Rules = append(set.Rules, entry)
	}
	return []routing.RuleLayer{layerFor(owner, "database", set)}, nil
}

// Name implements RulesSource.
func (DatabaseRules) Name() string { return "database" }

// UsesStorage implements RulesSource.
func (DatabaseRules) UsesStorage() bool { return true }

// Put stores (or replaces) a rule of owner, at position (nil: its current place, or last),
// recording who changed it. Run it with the owner's storage bound.
func (DatabaseRules) Put(ctx context.Context, owner gateway.Owner, entry routing.RuleEntry, position *int64, updatedBy *string) error {
	if entry.Rule != nil {
		if err := entry.Rule.CheckShape(); err != nil {
			return err
		}
	}
	id := entry.ID()
	var priority int64
	enabled, locked := true, false
	switch {
	case entry.Rule != nil:
		priority, enabled, locked = entry.Rule.Priority, entry.Rule.Enabled, entry.Rule.Locked && owner.IsCentral()
	case entry.Patch != nil:
		enabled = entry.Patch.Enabled
	}
	body := string(gateway.MustJSON(entry.JSONValue()))
	now := store.Now(ctx)
	scoped := func() *db.Query {
		return db.Table(store.RoutingRules).WhereEq("tenant_id", owner.Key()).WhereEq("rule_id", id)
	}
	versions, err := scoped().Select("version").Get[struct {
		Version int64 `db:"version"`
	}](ctx)
	if err != nil {
		return store.Wrap(err)
	}
	var at int64
	switch {
	case position != nil:
		at = *position
	case len(versions) > 0:
		rows, err := scoped().Select("position").Get[struct {
			Position int64 `db:"position"`
		}](ctx)
		if err != nil {
			return store.Wrap(err)
		}
		if len(rows) > 0 {
			at = rows[0].Position
		}
	default:
		count, err := db.Table(store.RoutingRules).WhereEq("tenant_id", owner.Key()).Count(ctx)
		if err != nil {
			return store.Wrap(err)
		}
		at = int64(count)
	}
	var actor any
	if updatedBy != nil {
		actor = *updatedBy
	}
	values := db.Values{
		"position":   at,
		"priority":   priority,
		"enabled":    enabled,
		"locked":     locked,
		"body":       body,
		"updated_by": actor,
		"updated_at": now,
	}
	if len(versions) > 0 {
		values["version"] = versions[0].Version + 1
		_, err := scoped().Update(ctx, values)
		return store.Wrap(err)
	}
	values["tenant_id"] = owner.Key()
	values["rule_id"] = id
	values["version"] = int64(1)
	values["created_at"] = now
	return store.Wrap(db.Table(store.RoutingRules).Insert(ctx, values))
}

// Delete removes a rule of owner; false when there was none.
func (DatabaseRules) Delete(ctx context.Context, owner gateway.Owner, id string) (bool, error) {
	n, err := db.Table(store.RoutingRules).WhereEq("tenant_id", owner.Key()).WhereEq("rule_id", id).Delete(ctx)
	if err != nil {
		return false, store.Wrap(err)
	}
	return n > 0, nil
}
