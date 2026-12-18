package settings

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"slices"
	"strings"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Value is one stored setting: its JSON value and, for a central value, whether tenants can't
// override it.
type Value struct {
	Value  any
	Locked bool
}

// Values are a settings group's stored properties, by property name.
type Values map[string]Value

// Provider is a source of per-owner setting values (normally the settings table).
type Provider interface {
	// Load returns the values of group stored for owner; properties it has nothing for are left
	// out. A failed read is an error: a value that can't be read is never replaced by a default.
	Load(ctx context.Context, owner gateway.Owner, group string) (Values, error)
}

// MemoryProvider holds setting values in memory (tests, or values built in code).
type MemoryProvider struct {
	mu   sync.RWMutex
	rows map[[2]string]Values
}

// NewMemoryProvider is an empty in-memory provider.
func NewMemoryProvider() *MemoryProvider {
	return &MemoryProvider{rows: map[[2]string]Values{}}
}

// Set stores property name of group for owner.
func (p *MemoryProvider) Set(owner gateway.Owner, group, name string, value Value) *MemoryProvider {
	p.mu.Lock()
	defer p.mu.Unlock()
	key := [2]string{owner.Key(), group}
	if p.rows[key] == nil {
		p.rows[key] = Values{}
	}
	p.rows[key][name] = value
	return p
}

// Load returns a copy of the values stored for owner and group.
func (p *MemoryProvider) Load(_ context.Context, owner gateway.Owner, group string) (Values, error) {
	p.mu.RLock()
	defer p.mu.RUnlock()
	out := Values{}
	for k, v := range p.rows[[2]string{owner.Key(), group}] {
		out[k] = v
	}
	return out, nil
}

type kind int

const (
	kindOption kind = iota
	kindSecret
	kindEncrypted
	kindMaybeEncrypted
)

type field struct {
	property string
	key      string
	kind     kind
}

// CredentialMap says how one settings group maps to a driver's config: which property fills
// which credential or option, which are encrypted, and which properties hold the mode and
// whether the gateway is enabled. No group or property name is hard-coded.
type CredentialMap struct {
	group   string
	fields  []field
	mode    string
	enabled string
	driver  string
}

// NewCredentialMap is a map reading settings group group.
func NewCredentialMap(group string) *CredentialMap { return &CredentialMap{group: group} }

func (m *CredentialMap) push(key, property string, k kind) *CredentialMap {
	m.fields = append(m.fields, field{property: property, key: key, kind: k})
	return m
}

// Field reads driver option key from property (plain text).
func (m *CredentialMap) Field(key, property string) *CredentialMap {
	return m.push(key, property, kindOption)
}

// Secret reads driver secret key from property, stored in plain text.
func (m *CredentialMap) Secret(key, property string) *CredentialMap {
	return m.push(key, property, kindSecret)
}

// Encrypted reads driver secret key from property, stored encrypted with Crypt::encrypt or
// Crypt::encryptString. A value that doesn't decrypt is an error, never used as is.
func (m *CredentialMap) Encrypted(key, property string) *CredentialMap {
	return m.push(key, property, kindEncrypted)
}

// MaybeEncrypted reads driver secret key from property, decrypted when it is a Crypt envelope
// and used as is otherwise (while an application migrates its values to encryption).
func (m *CredentialMap) MaybeEncrypted(key, property string) *CredentialMap {
	return m.push(key, property, kindMaybeEncrypted)
}

// ModeField reads the mode from property: live/production/prod is live,
// test/sandbox/staging/testing is sandbox; anything else is an error (never live by accident).
func (m *CredentialMap) ModeField(property string) *CredentialMap {
	m.mode = property
	return m
}

// EnabledField reads whether the gateway is enabled from property (a falsy value disables new
// checkouts; webhooks of earlier payments are still verified).
func (m *CredentialMap) EnabledField(property string) *CredentialMap {
	m.enabled = property
	return m
}

// Driver sets the driver behind this config, when the config name isn't the driver's.
func (m *CredentialMap) Driver(driver string) *CredentialMap {
	m.driver = driver
	return m
}

// Group is the settings group.
func (m *CredentialMap) Group() string { return m.group }

// Base supplies the configured (environment) config of a gateway name: its driver, mode and the
// common options that stay for a settings-backed owner.
type Base interface {
	Driver(name string) *gateway.DriverConfig
}

// BaseConfigs is a Base from a fixed set of configs, by name; a name without one is a bare
// sandbox config using the driver of the same name.
type BaseConfigs map[string]*gateway.DriverConfig

// Driver returns name's config.
func (b BaseConfigs) Driver(name string) *gateway.DriverConfig {
	if c, ok := b[name]; ok && c != nil {
		return c.Clone()
	}
	return gateway.NewDriverConfig(name)
}

// LooksEncrypted reports whether value looks like a Laravel Crypt envelope: base64 of a JSON
// object with iv, value and mac.
func LooksEncrypted(value string) bool {
	text := strings.TrimSpace(value)
	if strings.ContainsAny(text, "\r\n") {
		return false
	}
	data, err := base64.StdEncoding.Strict().DecodeString(text)
	if err != nil {
		return false
	}
	var envelope map[string]json.RawMessage
	if json.Unmarshal(data, &envelope) != nil || envelope == nil {
		return false
	}
	_, iv := envelope["iv"]
	_, v := envelope["value"]
	_, mac := envelope["mac"]
	return iv && v && mac
}

// Credentials reads driver configs from settings groups, central and per tenant.
//
// Every owner is read on its own: a tenant gets only the rows stored for it, never the central
// account's secrets, unless InheritCentral says so (a platform whose tenants all sell through
// its account).
type Credentials struct {
	provider           Provider
	maps               map[string]*CredentialMap
	crypt              *Crypt
	inheritCentral     bool
	unmappedFromConfig bool
}

// NewCredentials is credentials read through provider.
func NewCredentials(provider Provider) *Credentials {
	return &Credentials{provider: provider, maps: map[string]*CredentialMap{}, unmappedFromConfig: true}
}

// Map reads driver config name with m.
func (c *Credentials) Map(name string, m *CredentialMap) *Credentials {
	c.maps[name] = m
	return c
}

// WithCrypt decrypts with crypt instead of the application key (APP_KEY; values written by
// another application).
func (c *Credentials) WithCrypt(crypt *Crypt) *Credentials {
	c.crypt = crypt
	return c
}

// InheritCentral uses the central rows for a tenant that has none for a driver (tenants selling
// through the platform's account). Off by default.
func (c *Credentials) InheritCentral(inherit bool) *Credentials {
	c.inheritCentral = inherit
	return c
}

// UnmappedFromConfig says whether drivers without a map fall back to the base config (default
// true); otherwise they are not configured.
func (c *Credentials) UnmappedFromConfig(fallback bool) *Credentials {
	c.unmappedFromConfig = fallback
	return c
}

func (c *Credentials) decrypt(group, property, payload string) (string, error) {
	crypt := c.crypt
	if crypt == nil {
		var err error
		if crypt, err = CryptFromEnv(); err != nil {
			return "", err
		}
	}
	plain, err := crypt.DecryptString(payload)
	if err != nil {
		return "", gateway.ErrConfig("settings `%s.%s`: %s", group, property, gateway.AsError(err).Message)
	}
	// Crypt::encrypt serializes the value first; Crypt::encryptString doesn't.
	value, err := Unserialize(plain)
	if err != nil {
		return plain, nil
	}
	text, ok := settingText(value)
	if !ok {
		return "", gateway.ErrConfig("settings `%s.%s` decrypted to null", group, property)
	}
	return text, nil
}

func (c *Credentials) rows(ctx context.Context, owner gateway.Owner, m *CredentialMap) (Values, error) {
	rows, err := c.provider.Load(ctx, owner, m.group)
	if err != nil {
		return nil, err
	}
	if len(rows) == 0 && c.inheritCentral && !owner.IsCentral() {
		return c.provider.Load(ctx, gateway.CentralOwner, m.group)
	}
	return rows, nil
}

// Read is the config for gateway name of owner, read from its settings group. base supplies the
// configured driver, mode and common options (nil: a bare sandbox config named after the
// driver). A name without a map is base's config (or not_configured when UnmappedFromConfig is
// off).
//
// Provider errors, a value that doesn't decrypt and an unknown mode are errors.
func (c *Credentials) Read(ctx context.Context, owner gateway.Owner, name string, base Base) (*gateway.DriverConfig, error) {
	if base == nil {
		base = BaseConfigs(nil)
	}
	m, ok := c.maps[name]
	if !ok {
		if c.unmappedFromConfig {
			return base.Driver(name), nil
		}
		return nil, gateway.ErrNotConfigured(name, "a settings map")
	}
	rows, err := c.rows(ctx, owner, m)
	if err != nil {
		return nil, err
	}
	defaults := base.Driver(name)
	driver := m.driver
	if driver == "" {
		driver = defaults.Driver
	}
	config := gateway.NewDriverConfig(driver).Named(name).WithMode(defaults.Mode)
	// Availability and display options from the base config stay; credentials don't leak from
	// the environment into a settings-backed owner.
	for key, value := range defaults.Options {
		if slices.Contains(gateway.CommonOptions, key) {
			config.Options[key] = value
		}
	}
	for _, f := range m.fields {
		row, ok := rows[f.property]
		if !ok {
			continue
		}
		value, ok := settingText(row.Value)
		if !ok || value == "" {
			continue
		}
		switch {
		case f.kind == kindEncrypted, f.kind == kindMaybeEncrypted && LooksEncrypted(value):
			if value, err = c.decrypt(m.group, f.property, value); err != nil {
				return nil, err
			}
		}
		if f.kind == kindOption {
			config.Options[f.key] = value
		} else {
			config.Credentials[f.key] = gateway.Secret(value)
		}
	}
	if m.mode != "" {
		if row, ok := rows[m.mode]; ok {
			if mode, ok := settingText(row.Value); ok {
				parsed, err := parseMode(mode, m.group)
				if err != nil {
					return nil, err
				}
				config.Mode = parsed
			}
		}
	}
	if m.enabled != "" {
		if row, ok := rows[m.enabled]; ok {
			if truthy(row.Value) {
				config.Options["enabled"] = "true"
			} else {
				config.Options["enabled"] = "false"
			}
		}
	}
	return config, nil
}

// settingText is a stored value as text: false for null; strings as they are, numbers and
// booleans as JSON writes them, arrays and objects as compact JSON.
func settingText(value any) (string, bool) {
	switch v := value.(type) {
	case nil:
		return "", false
	case string:
		return v, true
	case bool:
		if v {
			return "true", true
		}
		return "false", true
	}
	if n, ok := numberOf(value); ok && !n.invalid {
		return n.text(), true
	}
	text, err := jsonText(value)
	if err != nil {
		b, _ := json.Marshal(value)
		return string(b), true
	}
	return text, true
}

func parseMode(value, group string) (gateway.Mode, error) {
	switch v := asciiLower(strings.TrimSpace(value)); v {
	case "live", "production", "prod":
		return gateway.Live, nil
	case "test", "sandbox", "staging", "testing":
		return gateway.Sandbox, nil
	default:
		return "", gateway.ErrConfig("settings group `%s`: unknown mode `%s`", group, v)
	}
}

func truthy(value any) bool {
	switch v := value.(type) {
	case bool:
		return v
	case string:
		switch asciiLower(strings.TrimSpace(v)) {
		case "", "0", "false", "no", "off":
			return false
		}
		return true
	}
	if n, ok := numberOf(value); ok {
		return n.isInt && n.i != 0
	}
	return false
}

// asciiLower lowercases ASCII letters only.
func asciiLower(s string) string {
	b := []byte(s)
	for i, c := range b {
		if 'A' <= c && c <= 'Z' {
			b[i] = c + 'a' - 'A'
		}
	}
	return string(b)
}
