package egypay

import (
	"maps"
	"os"
	"slices"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
)

// WebhookConfig is how webhooks are processed.
type WebhookConfig struct {
	// Queue processes verified webhooks on the queue instead of during the request.
	Queue bool
	// QueueName is the queue webhook jobs run on.
	QueueName string
	// Tolerance is the replay window in seconds for signed timestamps (0: each driver's own).
	Tolerance uint64
}

// ReturnConfig is where the return route sends the payer.
type ReturnConfig struct {
	SuccessURL string
	FailureURL string
	PendingURL string
}

// RoutingConfig is the routed checkout's settings that the core reads.
type RoutingConfig struct {
	// Route is the routed checkout's gateway order (primary first).
	Route []string
	// CircuitThreshold is how many outages in a row open a gateway's circuit.
	CircuitThreshold uint32
	// CircuitCooldown is how long (seconds) an open circuit stays open.
	CircuitCooldown uint64
	// Rules are the central routing rules from the configuration (EGYPAY_ROUTING_RULES or
	// EGYPAY_ROUTING_RULES_PATH); nil without any.
	Rules *routing.RuleSet
	// RulesError is why the configured rules couldn't be read: routing fails closed until it is
	// fixed.
	RulesError string
	// RulesTable reads rules from the payment_routing_rules table too (EGYPAY_ROUTING_RULES_TABLE).
	RulesTable bool
	// AdminRoutes registers the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES).
	AdminRoutes bool
	// Fx is the FX rounding, markup and quote lifetime.
	Fx fx.Settings
	// Rates are static exchange rates (EGYPAY_FX_RATES).
	Rates string
}

// Config is egypay's configuration. [DefaultConfig] holds the defaults and [FromEnv] reads the
// environment.
type Config struct {
	// Default is the gateway used when a call names none.
	Default string
	// Mode is the default mode of every gateway.
	Mode gateway.Mode
	// Prefix is where the routes are mounted (without slashes).
	Prefix string
	// Routes mounts the webhook, callback and return routes.
	Routes bool
	// StatusRoute mounts GET /{prefix}/transactions/{reference}.
	StatusRoute bool
	// AppURL is the base of the webhook and return URLs sent to providers.
	AppURL  string
	Webhook WebhookConfig
	Returns ReturnConfig
	// HTTPTimeout is the provider call timeout in seconds.
	HTTPTimeout uint64
	// ReconcileAfter is how many minutes a payment stays open before reconciliation inquires it.
	ReconcileAfter uint64
	// ReconcileMaxAgeDays is how old (days) a payment reconciliation still inquires.
	ReconcileMaxAgeDays uint64
	// Storage is where the tables live (central or scoped).
	Storage gateway.Storage
	Routing RoutingConfig
	// CallbackGateways are the gateways the single callback URL tries (empty: every configured
	// one).
	CallbackGateways []string
	// Drivers are the gateways' configs by name.
	Drivers map[string]*gateway.DriverConfig
}

// DefaultConfig is the configuration without any environment.
func DefaultConfig() *Config {
	return &Config{
		Default:             "paymob",
		Mode:                gateway.Sandbox,
		Prefix:              "egypay",
		Routes:              true,
		StatusRoute:         false,
		AppURL:              "http://localhost",
		Webhook:             WebhookConfig{QueueName: "default"},
		Returns:             ReturnConfig{SuccessURL: "/", FailureURL: "/", PendingURL: "/"},
		HTTPTimeout:         30,
		ReconcileAfter:      15,
		ReconcileMaxAgeDays: 14,
		Storage:             gateway.StorageCentral,
		Routing:             RoutingConfig{CircuitThreshold: 5, CircuitCooldown: 60, Fx: fx.DefaultSettings()},
		Drivers:             map[string]*gateway.DriverConfig{},
	}
}

// OSEnv reads the process environment (unset and empty variables are absent).
func OSEnv(key string) (string, bool) {
	v, ok := os.LookupEnv(key)
	return v, ok && v != ""
}

// MapEnv reads variables from a map (for tests and embedding).
func MapEnv(vars map[string]string) gateway.Env {
	return func(key string) (string, bool) {
		v, ok := vars[key]
		return v, ok && v != ""
	}
}

func envBool(env gateway.Env, key string) (bool, bool) {
	v, ok := env(key)
	if !ok {
		return false, false
	}
	switch strings.ToLower(strings.TrimSpace(v)) {
	case "1", "true", "yes", "on":
		return true, true
	case "0", "false", "no", "off":
		return false, true
	}
	return false, false
}

func envUint(env gateway.Env, key string) (uint64, bool) {
	v, ok := env(key)
	if !ok {
		return 0, false
	}
	n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64)
	return n, err == nil
}

// FromEnv reads the configuration from env (see the package documentation for the variables).
// Every built-in driver plus those EGYPAY_DRIVERS lists gets a config read from
// EGYPAY_<NAME>_<KEY>.
func FromEnv(env gateway.Env) *Config {
	if env == nil {
		env = OSEnv
	}
	c := DefaultConfig()
	if v, ok := env("EGYPAY_DEFAULT"); ok {
		c.Default = strings.TrimSpace(v)
	}
	if v, ok := env("EGYPAY_MODE"); ok {
		if mode, err := gateway.ParseMode(v); err == nil {
			c.Mode = mode
		}
	}
	if v, ok := env("EGYPAY_PREFIX"); ok {
		c.Prefix = strings.Trim(v, "/")
	}
	if v, ok := envBool(env, "EGYPAY_ROUTES"); ok {
		c.Routes = v
	}
	if v, ok := envBool(env, "EGYPAY_STATUS_ROUTE"); ok {
		c.StatusRoute = v
	}
	if v, ok := env("APP_URL"); ok {
		c.AppURL = strings.TrimRight(v, "/")
	}
	if v, ok := envBool(env, "EGYPAY_WEBHOOK_QUEUE"); ok {
		c.Webhook.Queue = v
	}
	if v, ok := env("EGYPAY_WEBHOOK_QUEUE_NAME"); ok {
		c.Webhook.QueueName = v
	}
	if v, ok := envUint(env, "EGYPAY_WEBHOOK_TOLERANCE"); ok {
		c.Webhook.Tolerance = v
	}
	if v, ok := env("EGYPAY_RETURN_SUCCESS_URL"); ok {
		c.Returns.SuccessURL = v
	}
	if v, ok := env("EGYPAY_RETURN_FAILURE_URL"); ok {
		c.Returns.FailureURL = v
	}
	if v, ok := env("EGYPAY_RETURN_PENDING_URL"); ok {
		c.Returns.PendingURL = v
	}
	if v, ok := envUint(env, "EGYPAY_HTTP_TIMEOUT"); ok {
		c.HTTPTimeout = v
	}
	if v, ok := env("EGYPAY_STORAGE"); ok {
		if storage, ok := gateway.ParseStorage(v); ok {
			c.Storage = storage
		}
	}
	if v, ok := env("EGYPAY_ROUTE"); ok {
		c.Routing.Route = gateway.List(v)
	}
	if v, ok := envUint(env, "EGYPAY_CIRCUIT_THRESHOLD"); ok {
		c.Routing.CircuitThreshold = uint32(v)
	}
	if v, ok := envUint(env, "EGYPAY_CIRCUIT_COOLDOWN"); ok {
		c.Routing.CircuitCooldown = v
	}
	readRoutingEnv(env, &c.Routing)
	if v, ok := env("EGYPAY_CALLBACK_GATEWAYS"); ok {
		c.CallbackGateways = gateway.List(v)
	}
	if v, ok := envUint(env, "EGYPAY_RECONCILE_AFTER"); ok {
		c.ReconcileAfter = v
	}
	if v, ok := envUint(env, "EGYPAY_RECONCILE_MAX_AGE_DAYS"); ok {
		c.ReconcileMaxAgeDays = v
	}
	names := slices.Clone(drivers.Names)
	if v, ok := env("EGYPAY_DRIVERS"); ok {
		names = append(names, gateway.List(v)...)
	}
	for _, name := range names {
		d := gateway.NewDriverConfig(name).WithMode(c.Mode)
		d.ReadEnv(env, nil, nil)
		keys := drivers.ConfigKeys(d.Driver)
		d.ReadEnv(env, keys.Secrets, keys.Options)
		d.ReadEnv(env, nil, gateway.CommonOptions)
		c.Drivers[name] = d
	}
	return c
}

// Clone copies the configuration (driver configs included).
func (c *Config) Clone() *Config {
	out := *c
	out.Routing.Route = slices.Clone(c.Routing.Route)
	out.CallbackGateways = slices.Clone(c.CallbackGateways)
	out.Drivers = make(map[string]*gateway.DriverConfig, len(c.Drivers))
	for name, d := range c.Drivers {
		out.Drivers[name] = d.Clone()
	}
	return &out
}

// WithDriver adds or replaces a gateway's config.
func (c *Config) WithDriver(d *gateway.DriverConfig) *Config {
	if c.Drivers == nil {
		c.Drivers = map[string]*gateway.DriverConfig{}
	}
	c.Drivers[d.Name] = d
	return c
}

// WithDefault sets the default gateway.
func (c *Config) WithDefault(name string) *Config { c.Default = name; return c }

// WithRoute sets the routed checkout order.
func (c *Config) WithRoute(route ...string) *Config { c.Routing.Route = route; return c }

// WithStorage sets the storage.
func (c *Config) WithStorage(storage gateway.Storage) *Config { c.Storage = storage; return c }

// Driver is the config of gateway name, or a bare config using the driver of the same name.
func (c *Config) Driver(name string) *gateway.DriverConfig {
	if d, ok := c.Drivers[name]; ok {
		return d.Clone()
	}
	return gateway.NewDriverConfig(name).WithMode(c.Mode)
}

// DriverNames are the configured gateways' names, sorted.
func (c *Config) DriverNames() []string {
	return slices.Sorted(maps.Keys(c.Drivers))
}
