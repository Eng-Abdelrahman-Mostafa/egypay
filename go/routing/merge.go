package routing

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"sort"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Layering merges central and tenant rules into one ordered list:
//
//	1. Central rules, every source: later sources replace earlier ones by id.
//	2. The tenant's rules: replace unlocked central rules of the same id, or switch them off with
//	   {"id": "x", "enabled": false}; a tenant rule naming a locked central rule is ignored
//	   (locked_override_ignored).
//	3. Order: (layer, -priority, source order, position), layer 0 = central locked, 1 = tenant,
//	   2 = central unlocked.
//
// A central layer marked locked as a whole (a settings row's own lock) locks every rule in it and
// keeps tenants from adding rules at all.

func sortStrings(items []string) { sort.Strings(items) }

// LayerOwner is whose rules a layer holds.
type LayerOwner string

// The layer owners.
const (
	// OwnerCentral is the platform's.
	OwnerCentral LayerOwner = "central"
	// OwnerTenant is the tenant's (only inside a tenant scope).
	OwnerTenant LayerOwner = "tenant"
)

// RuleLayer is the rules one source holds for one owner.
type RuleLayer struct {
	// Owner is central or tenant.
	Owner LayerOwner `json:"owner"`
	// Source is the source's name (code, config, settings, database).
	Source string `json:"source"`
	// Rules are the rules.
	Rules RuleSet `json:"rules"`
	// Locked: every rule in it is locked, and tenants can't add rules (central layers only).
	Locked bool `json:"locked"`
}

// CentralLayer is a central layer.
func CentralLayer(source string, rules RuleSet) RuleLayer {
	return RuleLayer{Owner: OwnerCentral, Source: source, Rules: rules}
}

// TenantLayer is a tenant layer.
func TenantLayer(source string, rules RuleSet) RuleLayer {
	return RuleLayer{Owner: OwnerTenant, Source: source, Rules: rules}
}

// WithLock locks the whole layer.
func (l RuleLayer) WithLock() RuleLayer { l.Locked = true; return l }

// UnmarshalJSON reads a layer: owner, source and rules are required, locked defaults to false.
func (l *RuleLayer) UnmarshalJSON(data []byte) error {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return err
	}
	o, err := asObject(value, "layer")
	if err != nil {
		return err
	}
	out := RuleLayer{}
	if out.Owner, err = enumOf(o, "owner", OwnerCentral, OwnerTenant); err != nil {
		return err
	}
	if out.Source, err = o.str("source"); err != nil {
		return err
	}
	rules, ok := o.m["rules"]
	if !ok {
		return fmt.Errorf("layer: missing field `rules`")
	}
	if out.Rules, err = decodeRuleSet(rules); err != nil {
		return err
	}
	if out.Locked, err = o.boolOr("locked", false); err != nil {
		return err
	}
	*l = out
	return nil
}

// MergedRule is a rule in the merged order.
type MergedRule struct {
	// Rule is the rule.
	Rule Rule `json:"rule"`
	// LayerRank is 0 = central locked, 1 = tenant, 2 = central unlocked.
	LayerRank uint8 `json:"layer_rank"`
	// SourceOrder is the source's index in the layer list.
	SourceOrder int `json:"source_order"`
	// Position is the rule's index in its source.
	Position int `json:"position"`
	// Source is the source's name.
	Source string `json:"source"`
}

// MergedRules are the merged, ordered rules and the default route.
type MergedRules struct {
	// Rules are in evaluation order.
	Rules []MergedRule `json:"rules"`
	// Default is the default route.
	Default DefaultRoute `json:"default"`
}

// Diagnostic is a note from merging or validation.
type Diagnostic struct {
	// Code is the code (locked_override_ignored, duplicate_id, …).
	Code string `json:"code"`
	// Rule is the rule it concerns.
	Rule *string `json:"rule,omitempty"`
	// Message is a message for people.
	Message string `json:"message"`
}

func newDiagnostic(code, rule, message string) Diagnostic {
	d := Diagnostic{Code: code, Message: message}
	if rule != "" {
		d.Rule = &rule
	}
	return d
}

// IsLegacy reports no rules at all and the 0.2 default route.
func (m MergedRules) IsLegacy() bool {
	return len(m.Rules) == 0 && m.Default.Use == UseSettingsRoute && m.Default.Picker == nil
}

// ToRuleSet is the merged rules as one rule set (for export and display).
func (m MergedRules) ToRuleSet() RuleSet {
	set := NewRuleSet()
	for i := range m.Rules {
		rule := m.Rules[i].Rule
		set.Rules = append(set.Rules, RuleEntry{Rule: &rule})
	}
	def := m.Default
	set.Default = &def
	return set
}

// CanonicalJSON is the rule set document with keys sorted, no whitespace, every integer as a
// string, defaults written out.
func (m MergedRules) CanonicalJSON() string { return Canonical(m.ToRuleSet().JSONValue()) }

// Hash is the SHA-256 of CanonicalJSON, hex.
func (m MergedRules) Hash() string {
	sum := sha256.Sum256([]byte(m.CanonicalJSON()))
	return hex.EncodeToString(sum[:])
}

type slot struct {
	rule        Rule
	locked      bool
	sourceOrder int
	position    int
	source      string
	tenant      bool
}

// Merge merges layers (in source order) into one ordered list, with diagnostics.
func Merge(layers []RuleLayer) (MergedRules, []Diagnostic) {
	diagnostics := []Diagnostic{}
	slots := map[string]*slot{}
	var order []string
	var centralDefault, tenantDefault *DefaultRoute
	centralLocked := false
	for sourceOrder, layer := range layers {
		if layer.Owner != OwnerCentral {
			continue
		}
		centralLocked = centralLocked || layer.Locked
		if layer.Rules.Default != nil {
			def := *layer.Rules.Default
			centralDefault = &def
		}
		for position, entry := range layer.Rules.Rules {
			switch {
			case entry.Rule != nil:
				rule := *entry.Rule
				if _, ok := slots[rule.ID]; !ok {
					order = append(order, rule.ID)
				}
				slots[rule.ID] = &slot{rule: rule, locked: rule.Locked || layer.Locked,
					sourceOrder: sourceOrder, position: position, source: layer.Source}
			case entry.Patch != nil:
				if s, ok := slots[entry.Patch.ID]; ok {
					s.rule.Enabled = entry.Patch.Enabled
				}
			}
		}
	}
	for sourceOrder, layer := range layers {
		if layer.Owner != OwnerTenant {
			continue
		}
		if layer.Rules.Default != nil && !centralLocked {
			def := *layer.Rules.Default
			tenantDefault = &def
		}
		for position, entry := range layer.Rules.Rules {
			id := entry.ID()
			if s, ok := slots[id]; ok && s.locked && !s.tenant {
				diagnostics = append(diagnostics, newDiagnostic("locked_override_ignored", id,
					fmt.Sprintf("rule `%s` is locked centrally; the tenant's version is ignored", id)))
				continue
			}
			if centralLocked {
				diagnostics = append(diagnostics, newDiagnostic("locked_override_ignored", id,
					"the central rules are locked; tenants can't add rules"))
				continue
			}
			switch {
			case entry.Patch != nil:
				if s, ok := slots[id]; ok {
					s.rule.Enabled = entry.Patch.Enabled
				}
			case entry.Rule != nil:
				if _, ok := slots[id]; !ok {
					order = append(order, id)
				}
				rule := *entry.Rule
				// locked means something on central rules only.
				rule.Locked = false
				slots[id] = &slot{rule: rule, sourceOrder: sourceOrder, position: position,
					source: layer.Source, tenant: true}
			}
		}
	}
	rules := make([]MergedRule, 0, len(order))
	for _, id := range order {
		s, ok := slots[id]
		if !ok {
			continue
		}
		delete(slots, id)
		var rank uint8
		switch {
		case !s.tenant && s.locked:
			rank = 0
		case s.tenant:
			rank = 1
		default:
			rank = 2
		}
		rule := s.rule
		if !s.tenant {
			rule.Locked = s.locked
		}
		rules = append(rules, MergedRule{Rule: rule, LayerRank: rank, SourceOrder: s.sourceOrder,
			Position: s.position, Source: s.source})
	}
	sort.SliceStable(rules, func(i, j int) bool {
		a, b := rules[i], rules[j]
		if a.LayerRank != b.LayerRank {
			return a.LayerRank < b.LayerRank
		}
		if a.Rule.Priority != b.Rule.Priority {
			return a.Rule.Priority > b.Rule.Priority
		}
		if a.SourceOrder != b.SourceOrder {
			return a.SourceOrder < b.SourceOrder
		}
		return a.Position < b.Position
	})
	def := NewDefaultRoute()
	if tenantDefault != nil {
		def = *tenantDefault
	} else if centralDefault != nil {
		def = *centralDefault
	}
	return MergedRules{Rules: rules, Default: def}, diagnostics
}

// Single merges a single rule set as the only (central) layer.
func Single(rules RuleSet) MergedRules {
	merged, _ := Merge([]RuleLayer{CentralLayer("code", rules)})
	return merged
}

var _ json.Marshaler = RuleSet{}
