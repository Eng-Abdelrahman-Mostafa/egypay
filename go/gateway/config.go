package gateway

import (
	"encoding/json"
	"strconv"
	"strings"
)

// Mode selects the provider's sandbox or live base URLs.
type Mode string

// The modes.
const (
	Sandbox Mode = "sandbox"
	Live    Mode = "live"
)

// ParseMode accepts sandbox|test|staging and live|production|prod (any case); anything else is
// a config error, never live.
func ParseMode(value string) (Mode, error) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "sandbox", "test", "staging":
		return Sandbox, nil
	case "live", "production", "prod":
		return Live, nil
	}
	return "", ErrConfig("`%s` is not a mode (sandbox or live)", strings.ToLower(strings.TrimSpace(value)))
}

// IsLive reports live mode.
func (m Mode) IsLive() bool { return m == Live }

// Storage says where an owner's payment rows live.
type Storage string

// The storages.
const (
	// StorageCentral keeps every owner's rows in the central database (default).
	StorageCentral Storage = "central"
	// StorageScoped keeps each owner's rows on its own connection (a database per tenant).
	StorageScoped Storage = "scoped"
)

// ParseStorage parses central|scoped|tenant; ok is false for anything else.
func ParseStorage(value string) (Storage, bool) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "central":
		return StorageCentral, true
	case "scoped", "tenant":
		return StorageScoped, true
	}
	return "", false
}

// AmountPolicy is how a reported amount is checked against the attempt.
type AmountPolicy string

// The amount policies.
const (
	// AmountExact requires the exact amount (default).
	AmountExact AmountPolicy = "exact"
	// AmountAtLeast accepts at least the amount (providers that add a surcharge on their page).
	AmountAtLeast AmountPolicy = "at_least"
)

// ParseAmountPolicy parses exact|at_least|at-least|covers.
func ParseAmountPolicy(value string) (AmountPolicy, bool) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "exact":
		return AmountExact, true
	case "at_least", "at-least", "covers":
		return AmountAtLeast, true
	}
	return "", false
}

// CommonOptions are the options every gateway takes besides its driver's own.
var CommonOptions = []string{"enabled", "methods", "currencies", "min_minor", "max_minor",
	"amount_policy", "label", "logo"}

// Secret is a credential: it prints and serializes as [redacted].
type Secret string

// Redacted is what secrets and sensitive values are replaced with.
const Redacted = "[redacted]"

// Expose returns the value.
func (s Secret) Expose() string { return string(s) }

// IsEmpty reports a blank value.
func (s Secret) IsEmpty() bool { return strings.TrimSpace(string(s)) == "" }

// String hides the value.
func (s Secret) String() string { return Redacted }

// GoString hides the value.
func (s Secret) GoString() string { return Redacted }

// MarshalJSON hides the value.
func (s Secret) MarshalJSON() ([]byte, error) { return json.Marshal(Redacted) }

// DriverConfig is one gateway's resolved configuration: its name, the built-in driver it uses,
// the mode, its credentials and options. It is passed to every driver call.
type DriverConfig struct {
	Name        string            `json:"name"`
	Driver      string            `json:"driver"`
	Mode        Mode              `json:"mode"`
	Credentials map[string]Secret `json:"credentials"`
	Options     map[string]string `json:"options"`
}

// NewDriverConfig is a config named after its driver, in sandbox mode.
func NewDriverConfig(driver string) *DriverConfig {
	return &DriverConfig{Name: driver, Driver: driver, Mode: Sandbox,
		Credentials: map[string]Secret{}, Options: map[string]string{}}
}

// Clone copies the config.
func (c *DriverConfig) Clone() *DriverConfig {
	out := *c
	out.Credentials = make(map[string]Secret, len(c.Credentials))
	for k, v := range c.Credentials {
		out.Credentials[k] = v
	}
	out.Options = make(map[string]string, len(c.Options))
	for k, v := range c.Options {
		out.Options[k] = v
	}
	return &out
}

// Using sets the driver.
func (c *DriverConfig) Using(driver string) *DriverConfig { c.Driver = driver; return c }

// Named sets the gateway name.
func (c *DriverConfig) Named(name string) *DriverConfig { c.Name = name; return c }

// WithMode sets the mode.
func (c *DriverConfig) WithMode(mode Mode) *DriverConfig { c.Mode = mode; return c }

// Credential sets a credential.
func (c *DriverConfig) Credential(key, value string) *DriverConfig {
	if c.Credentials == nil {
		c.Credentials = map[string]Secret{}
	}
	c.Credentials[key] = Secret(value)
	return c
}

// Option sets an option.
func (c *DriverConfig) Option(key, value string) *DriverConfig {
	if c.Options == nil {
		c.Options = map[string]string{}
	}
	c.Options[key] = value
	return c
}

// Secret is a non-blank credential, or not_configured.
func (c *DriverConfig) Secret(key string) (string, error) {
	if s, ok := c.Credentials[key]; ok && !s.IsEmpty() {
		return string(s), nil
	}
	return "", ErrNotConfigured(c.Name, key)
}

// Require is a non-blank option, or not_configured.
func (c *DriverConfig) Require(key string) (string, error) {
	if v, ok := c.Get(key); ok {
		return v, nil
	}
	return "", ErrNotConfigured(c.Name, key)
}

// Get is a trimmed, non-blank option.
func (c *DriverConfig) Get(key string) (string, bool) {
	v, ok := c.Options[key]
	if !ok {
		return "", false
	}
	v = strings.TrimSpace(v)
	return v, v != ""
}

// GetOr is an option or a default.
func (c *DriverConfig) GetOr(key, fallback string) string {
	if v, ok := c.Get(key); ok {
		return v
	}
	return fallback
}

// BaseURL is the base_url option, else the sandbox or live URL, without a trailing slash.
func (c *DriverConfig) BaseURL(sandbox, live string) string {
	base, ok := c.Get("base_url")
	if !ok {
		base = sandbox
		if c.Mode == Live {
			base = live
		}
	}
	return strings.TrimRight(base, "/")
}

// IsEnabled is false only for enabled = false|0|no|off.
func (c *DriverConfig) IsEnabled() bool {
	v, ok := c.Get("enabled")
	if !ok {
		return true
	}
	switch strings.ToLower(v) {
	case "false", "0", "no", "off":
		return false
	}
	return true
}

func csv(value string, ok bool) []string {
	if !ok {
		return nil
	}
	var out []string
	for _, part := range strings.Split(value, ",") {
		part = strings.ToLower(strings.TrimSpace(part))
		if part != "" {
			out = append(out, part)
		}
	}
	return out
}

// Methods is the methods option (lower case).
func (c *DriverConfig) Methods() []string { return csv(c.Get("methods")) }

// Currencies is the currencies option (upper case).
func (c *DriverConfig) Currencies() []string {
	out := csv(c.Get("currencies"))
	for i := range out {
		out[i] = strings.ToUpper(out[i])
	}
	return out
}

func (c *DriverConfig) intOption(key string) (int64, bool) {
	v, ok := c.Get(key)
	if !ok {
		return 0, false
	}
	n, err := strconv.ParseInt(v, 10, 64)
	return n, err == nil
}

// MinMinor is the min_minor option.
func (c *DriverConfig) MinMinor() (int64, bool) { return c.intOption("min_minor") }

// MaxMinor is the max_minor option.
func (c *DriverConfig) MaxMinor() (int64, bool) { return c.intOption("max_minor") }

// AmountPolicy is the amount_policy option (exact by default).
func (c *DriverConfig) AmountPolicy() AmountPolicy {
	if v, ok := c.Get("amount_policy"); ok {
		if p, ok := ParseAmountPolicy(v); ok {
			return p
		}
	}
	return AmountExact
}

// Label is the label option or the name.
func (c *DriverConfig) Label() string { return c.GetOr("label", c.Name) }

// Logo is the logo option or the driver.
func (c *DriverConfig) Logo() string { return c.GetOr("logo", c.Driver) }

// SecretValues lists the non-empty credential values (for redaction).
func (c *DriverConfig) SecretValues() []string {
	var out []string
	for _, s := range c.Credentials {
		if string(s) != "" {
			out = append(out, string(s))
		}
	}
	return out
}

// Env reads environment variables.
type Env func(key string) (string, bool)

// ReadEnv fills credentials and options from EGYPAY_<NAME>_<KEY>, plus _MODE and _DRIVER.
func (c *DriverConfig) ReadEnv(env Env, secrets, options []string) {
	prefix := "EGYPAY_" + EnvName(c.Name) + "_"
	for _, key := range secrets {
		if v, ok := env(prefix + strings.ToUpper(key)); ok {
			c.Credential(key, v)
		}
	}
	for _, key := range options {
		if v, ok := env(prefix + strings.ToUpper(key)); ok {
			c.Option(key, v)
		}
	}
	if v, ok := env(prefix + "MODE"); ok {
		if mode, err := ParseMode(v); err == nil {
			c.Mode = mode
		}
	}
	if v, ok := env(prefix + "DRIVER"); ok {
		c.Driver = v
	}
}

// EnvName is a gateway name's environment-variable segment: ASCII alphanumerics upper-cased,
// everything else '_'.
func EnvName(name string) string {
	var out strings.Builder
	for _, r := range name {
		switch {
		case r >= 'a' && r <= 'z':
			out.WriteRune(r - 32)
		case r >= 'A' && r <= 'Z', r >= '0' && r <= '9':
			out.WriteRune(r)
		default:
			out.WriteByte('_')
		}
	}
	return out.String()
}

// List splits a comma-separated list, trimming and dropping empty parts.
func List(value string) []string {
	var out []string
	for _, part := range strings.Split(value, ",") {
		if part = strings.TrimSpace(part); part != "" {
			out = append(out, part)
		}
	}
	return out
}
