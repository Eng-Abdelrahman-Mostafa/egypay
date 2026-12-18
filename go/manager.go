package egypay

import (
	"context"
	"log/slog"
	"maps"
	"slices"
	"strconv"
	"sync"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/circuit"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Egypay is the gateway manager: the configuration, the drivers, the credentials resolver,
// circuit breakers, the event dispatcher and (optionally) the database egypay's tables live in.
// It is safe for concurrent use. Build payments with [Egypay.Payments].
type Egypay struct {
	config *Config

	mu       sync.RWMutex
	gateways map[string]gateway.Gateway
	fakes    map[string]gateway.Gateway
	resolver CredentialsResolver
	keys     gateway.KeyStore
	events   Dispatcher
	conn     *db.DB
	tenants  TenantResolver
	queue    JobDispatcher
	logger   *slog.Logger
	circuits *circuit.Breaker
	// routing holds the routed checkout's state: fees, rates, rule sources, settings providers.
	routing *routingState
	// extras holds the application encrypter and the payout drivers (cards.go, payouts.go).
	extras *extrasState
}

// New is a manager for config with every built-in driver ([DefaultConfig] when config is nil).
func New(config *Config) *Egypay {
	if config == nil {
		config = DefaultConfig()
	}
	gateways := map[string]gateway.Gateway{}
	for _, g := range drivers.BuiltIn() {
		gateways[g.Name()] = g
	}
	return &Egypay{
		config:   config,
		gateways: gateways,
		fakes:    map[string]gateway.Gateway{},
		resolver: ConfigCredentials{},
		keys:     gateway.NewHTTPKeyStore(),
		circuits: circuit.New(config.Routing.CircuitThreshold, time.Duration(config.Routing.CircuitCooldown)*time.Second),
		routing:  newRoutingState(config),
	}
}

// Config is the manager's configuration (do not change it after the manager is in use).
func (e *Egypay) Config() *Config { return e.config }

// Circuits are the per-(owner, gateway) circuit breakers.
func (e *Egypay) Circuits() *circuit.Breaker { return e.circuits }

// SetDatabase makes egypay run its queries on conn when a context carries no connection of its
// own (an application's context or a transaction on conn are used as they are).
func (e *Egypay) SetDatabase(conn *db.DB) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.conn = conn
	return e
}

// SetEvents sets where egypay's events are dispatched (nil: nowhere).
func (e *Egypay) SetEvents(events Dispatcher) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.events = events
	return e
}

// SetTenancy enables tenants: URLs carry the tenant, the tenant segment of a webhook or return
// URL is resolved with tenants, and (unless ResolveCredentialsWith chose otherwise) each tenant's
// credentials come from its egypay data ([TenantCredentials], no fallback to the central account).
func (e *Egypay) SetTenancy(tenants TenantResolver) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.tenants = tenants
	// With tenancy, each tenant uses its own merchant accounts unless the application chose
	// another resolver.
	if _, isDefault := e.resolver.(ConfigCredentials); isDefault && tenants != nil {
		e.resolver = TenantCredentials{Tenants: tenants}
	}
	return e
}

// Tenancy is the tenant resolver (nil without tenancy).
func (e *Egypay) Tenancy() TenantResolver {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.tenants
}

// SetQueue sets how queued webhook processing is dispatched (EGYPAY_WEBHOOK_QUEUE); without
// one, queued processing runs during the request.
func (e *Egypay) SetQueue(queue JobDispatcher) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.queue = queue
	return e
}

// SetLogger sets the logger (slog.Default when unset).
func (e *Egypay) SetLogger(logger *slog.Logger) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.logger = logger
	return e
}

// SetKeyStore sets where drivers that verify with fetched public keys read them.
func (e *Egypay) SetKeyStore(keys gateway.KeyStore) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.keys = keys
	return e
}

// ResolveCredentialsWith sets how each owner's gateway configs are resolved.
func (e *Egypay) ResolveCredentialsWith(resolver CredentialsResolver) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.resolver = resolver
	return e
}

// Extend adds (or replaces) a driver under its own name.
func (e *Egypay) Extend(g gateway.Gateway) *Egypay { return e.ExtendAs(g.Name(), g) }

// ExtendAs adds (or replaces) a driver under name.
func (e *Egypay) ExtendAs(name string, g gateway.Gateway) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.gateways[name] = g
	return e
}

// Fake makes the gateway named name use a fresh fake driver (whatever driver its config names)
// and returns it, so a test can script the provider.
func (e *Egypay) Fake(name string) *fake.Gateway {
	g := fake.New()
	e.mu.Lock()
	defer e.mu.Unlock()
	e.fakes[name] = g
	return g
}

// Has reports a driver named name.
func (e *Egypay) Has(name string) bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	_, ok := e.gateways[name]
	return ok
}

// Names are the drivers' names, sorted.
func (e *Egypay) Names() []string {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return slices.Sorted(maps.Keys(e.gateways))
}

// Gateway is the driver named name.
func (e *Egypay) Gateway(name string) (gateway.Gateway, error) {
	e.mu.RLock()
	defer e.mu.RUnlock()
	g, ok := e.gateways[name]
	if !ok {
		return nil, gateway.ErrUnknownDriver(name)
	}
	return g, nil
}

func (e *Egypay) snapshot() (CredentialsResolver, gateway.KeyStore, Dispatcher, *db.DB, JobDispatcher, *slog.Logger) {
	e.mu.RLock()
	defer e.mu.RUnlock()
	logger := e.logger
	if logger == nil {
		logger = slog.Default()
	}
	return e.resolver, e.keys, e.events, e.conn, e.queue, logger
}

func (e *Egypay) log() *slog.Logger {
	_, _, _, _, _, logger := e.snapshot()
	return logger
}

// Bind is ctx bound to egypay's database: ctx as it is when no database was set or ctx already
// runs in a transaction on it, otherwise ctx carrying the database.
func (e *Egypay) Bind(ctx context.Context) context.Context {
	_, _, _, conn, _, _ := e.snapshot()
	if conn == nil {
		return ctx
	}
	return conn.Within(ctx).Context(ctx)
}

// Dispatch sends an event to the dispatcher (nothing without one).
func (e *Egypay) Dispatch(ctx context.Context, event any) error {
	_, _, events, _, _, _ := e.snapshot()
	if events == nil {
		return nil
	}
	return events.Dispatch(db.Outside(ctx), event)
}

// Driver is the gateway name of the owner ctx stands for (see [Owner]).
func (e *Egypay) Driver(ctx context.Context, name string) (*Driver, error) {
	return e.DriverFor(ctx, CurrentOwner(ctx), name)
}

// DriverFor is gateway name with owner's credentials.
func (e *Egypay) DriverFor(ctx context.Context, owner gateway.Owner, name string) (*Driver, error) {
	resolver, keys, _, _, _, _ := e.snapshot()
	// Bound to egypay's database, so a resolver reading a settings table finds its connection.
	config, err := resolver.Resolve(e.Bind(ctx), owner, name, e.config)
	if err != nil {
		return nil, err
	}
	if config.Name == "" {
		config.Name = name
	}
	if config.Driver == "" {
		config.Driver = config.Name
	}
	e.mu.RLock()
	g, faked := e.fakes[name]
	e.mu.RUnlock()
	if !faked {
		g, err = e.Gateway(config.Driver)
		if err != nil {
			if g, err = e.Gateway(name); err != nil {
				return nil, err
			}
		}
	}
	return &Driver{gateway: g, config: config, owner: owner.Key(), circuits: e.circuits, keys: keys}, nil
}

// DefaultDriverName is the gateway a call without one uses: the tenant's own default (its
// egypay data's "default") inside a tenant, else the configured default.
func (e *Egypay) DefaultDriverName(ctx context.Context) string {
	if tenant, ok := CurrentTenant(ctx); ok {
		if tenants := e.Tenancy(); tenants != nil {
			if data, found, err := tenants.Tenant(ctx, tenant); err == nil && found {
				if name, ok := data["default"].(string); ok && name != "" {
					return name
				}
			}
		}
	}
	return e.config.Default
}

// DriverWith is a driver for an explicit config (no owner, no circuit).
func (e *Egypay) DriverWith(config *gateway.DriverConfig) (*Driver, error) {
	g, err := e.Gateway(config.Driver)
	if err != nil {
		return nil, err
	}
	_, keys, _, _, _, _ := e.snapshot()
	return &Driver{gateway: g, config: config, keys: keys}, nil
}

// Driver is a gateway with one owner's resolved config. Every provider call goes through it:
// it refuses to call a provider inside a database transaction and keeps the circuit breaker.
type Driver struct {
	gateway  gateway.Gateway
	config   *gateway.DriverConfig
	owner    string
	circuits *circuit.Breaker
	keys     gateway.KeyStore
}

// Name is the gateway's name.
func (d *Driver) Name() string { return d.config.Name }

// Config is the resolved config.
func (d *Driver) Config() *gateway.DriverConfig { return d.config }

// Gateway is the driver implementation.
func (d *Driver) Gateway() gateway.Gateway { return d.gateway }

// Capabilities are the driver's capabilities.
func (d *Driver) Capabilities() gateway.Capabilities { return d.gateway.Capabilities() }

// CircuitClosed reports whether the gateway's circuit lets calls through.
func (d *Driver) CircuitClosed(ctx context.Context) bool {
	return d.circuits == nil || d.circuits.IsClosed(ctx, d.owner, d.config.Name)
}

func (d *Driver) record(ctx context.Context, err error) {
	if d.circuits != nil {
		d.circuits.Record(ctx, d.owner, d.config.Name, err)
	}
}

// outside refuses provider calls inside a database transaction: a slow provider would hold
// the transaction's locks, and a rolled back transaction would forget what the provider did.
func (d *Driver) outside(ctx context.Context) error {
	if db.InTransaction(ctx) {
		return gateway.ErrFramework("egypay refused to call provider `%s` inside a database transaction", d.config.Name)
	}
	return nil
}

// Checkout starts a payment with the provider.
func (d *Driver) Checkout(ctx context.Context, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	if err := request.Validate(); err != nil {
		return nil, err
	}
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	if !d.CircuitClosed(ctx) {
		return nil, gateway.ErrCircuitOpen(d.config.Name)
	}
	checkout, err := d.gateway.Checkout(ctx, d.config, request)
	d.record(ctx, err)
	return checkout, err
}

// ChargeSaved charges a saved card.
func (d *Driver) ChargeSaved(ctx context.Context, request *gateway.CheckoutRequest, card *gateway.CardToken) (*gateway.Checkout, error) {
	if err := request.Validate(); err != nil {
		return nil, err
	}
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	if !d.CircuitClosed(ctx) {
		return nil, gateway.ErrCircuitOpen(d.config.Name)
	}
	checkout, err := d.gateway.ChargeSaved(ctx, d.config, request, card)
	d.record(ctx, err)
	return checkout, err
}

// Complete asks the provider to complete a payment that needs it.
func (d *Driver) Complete(ctx context.Context, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	return d.gateway.Complete(ctx, d.config, payment)
}

// Inquire asks the provider for a payment's state.
func (d *Driver) Inquire(ctx context.Context, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	inquiry, err := d.gateway.Inquire(ctx, d.config, payment)
	d.record(ctx, err)
	return inquiry, err
}

// Refund refunds (part of) a payment.
func (d *Driver) Refund(ctx context.Context, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	if request.Amount.Minor <= 0 || request.Amount.Currency != payment.Amount.Currency {
		return nil, gateway.ErrInvalidRequest("cannot refund %s of a %s payment", request.Amount, payment.Amount)
	}
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	return d.gateway.Refund(ctx, d.config, payment, request)
}

// Void voids a payment.
func (d *Driver) Void(ctx context.Context, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	return d.gateway.Void(ctx, d.config, payment)
}

// Capture captures an authorized payment.
func (d *Driver) Capture(ctx context.Context, payment *gateway.PaymentRef, amount gateway.Money) (*gateway.OperationResult, error) {
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	return d.gateway.Capture(ctx, d.config, payment, amount)
}

// Cancel cancels an open payment.
func (d *Driver) Cancel(ctx context.Context, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	if err := d.outside(ctx); err != nil {
		return nil, err
	}
	return d.gateway.Cancel(ctx, d.config, payment)
}

// VerifyWebhook verifies a webhook's signature and parses it.
func (d *Driver) VerifyWebhook(ctx context.Context, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	return gateway.VerifyWebhook(ctx, d.gateway, d.config, request, d.keys)
}

// ClaimsWebhook reports whether the request looks like this provider's webhook.
func (d *Driver) ClaimsWebhook(request *gateway.IncomingRequest) bool {
	return d.gateway.ClaimsWebhook(request)
}

// WebhookTolerance is the replay window in seconds: the gateway's webhook_tolerance option,
// else global when set, else the driver's own.
func (d *Driver) WebhookTolerance(global uint64) uint64 {
	if v, ok := d.config.Get("webhook_tolerance"); ok {
		if n, err := strconv.ParseUint(v, 10, 64); err == nil {
			return n
		}
	}
	if global > 0 {
		return global
	}
	return d.gateway.WebhookTolerance()
}

// VerifyReturn verifies a return redirect.
func (d *Driver) VerifyReturn(ctx context.Context, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	return d.gateway.VerifyReturn(ctx, d.config, request)
}

// WebhookAck is what the provider expects back from a webhook.
func (d *Driver) WebhookAck() gateway.WebhookAck { return d.gateway.WebhookAck() }

// availability checks that a gateway may take a checkout: enabled, configured, offering the
// methods, taking the currency, within its limits.
func availability(d *Driver, amount gateway.Money, methods []string, checkLimits bool) error {
	config := d.config
	unavailable := func(reason string) error { return gateway.ErrUnavailable(config.Name, reason) }
	if !config.IsEnabled() {
		return unavailable("disabled")
	}
	if missing := d.gateway.ConfigKeys().Missing(config); len(missing) > 0 {
		return gateway.ErrNotConfigured(config.Name, joinComma(missing))
	}
	caps := d.Capabilities()
	allowed := config.Methods()
	for _, method := range methods {
		if method == "other" {
			continue
		}
		if len(caps.Methods) > 0 && !slices.Contains(caps.Methods, method) {
			return unavailable("does not offer " + method)
		}
		if len(allowed) > 0 && !slices.Contains(allowed, method) {
			return unavailable(method + " is not enabled")
		}
	}
	code := string(amount.Currency)
	if currencies := config.Currencies(); len(currencies) > 0 && !slices.Contains(currencies, code) {
		return unavailable("does not take " + code)
	}
	if caps.Currencies.Currencies != nil && !slices.Contains(caps.Currencies.Currencies, code) {
		return unavailable("does not take " + code)
	}
	if min, ok := caps.Currencies.Minimums[code]; ok && amount.Minor < min {
		return unavailable("below the provider's minimum of " + gateway.NewMoney(min, amount.Currency).Decimal())
	}
	if !checkLimits {
		return nil
	}
	if min, ok := config.MinMinor(); ok && amount.Minor < min {
		return unavailable("below the minimum of " + gateway.NewMoney(min, amount.Currency).Decimal())
	}
	if max, ok := config.MaxMinor(); ok && amount.Minor > max {
		return unavailable("above the maximum of " + gateway.NewMoney(max, amount.Currency).Decimal())
	}
	return nil
}

func joinComma(parts []string) string {
	out := ""
	for i, p := range parts {
		if i > 0 {
			out += ", "
		}
		out += p
	}
	return out
}
