package egypay

import (
	"context"
	"sync"

	laravel "go.laravel.com"
	"go.laravel.com/config"
	"go.laravel.com/queue"
	"go.laravel.com/routing"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/migrations"
)

// Package installs egypay in a Laravel Go application: the manager as the package's services
// (From(ctx) returns it), the migrations, the routes under /{EGYPAY_PREFIX} (unless
// EGYPAY_ROUTES=false), the console commands and the queued webhook job. Events go to the
// application's event dispatcher; queries run on the application's database.
type Package struct {
	// Config, when set, is used instead of reading the EGYPAY_* environment.
	Config *Config
	// Tenancy, when set, enables tenants (see [Egypay.SetTenancy]).
	Tenancy TenantResolver
	// Configure, when set, adjusts the manager once it is built (extra drivers, a credentials
	// resolver…).
	Configure func(e *Egypay)
	// WithoutMigrations leaves egypay's migrations out of the central ones (with a database per
	// tenant, when only tenants take payments: run migrations.Tenant in every tenant database
	// instead). Unless EGYPAY_STORAGE is set, it also selects storage `scoped`.
	WithoutMigrations bool

	once   sync.Once
	egypay *Egypay
}

// Egypay is the package's manager (built by the first Register).
func (p *Package) Egypay() *Egypay { return p.egypay }

// Register implements laravel.Package.
func (p *Package) Register(app *laravel.Registrar) error {
	p.once.Do(func() {
		cfg := p.Config
		if cfg == nil {
			env := envOf(app.Env())
			cfg = FromEnv(env)
			if _, set := env("EGYPAY_STORAGE"); p.WithoutMigrations && !set {
				cfg.Storage = gateway.StorageScoped
			}
		}
		e := New(cfg).SetEvents(LaravelEvents{}).SetQueue(LaravelQueue{})
		if p.Tenancy != nil {
			e.SetTenancy(p.Tenancy)
		}
		if p.Configure != nil {
			p.Configure(e)
		}
		p.egypay = e
	})
	e := p.egypay
	app.Services(e)
	if !p.WithoutMigrations {
		app.Migrations(migrations.All()...)
	}
	if e.config.Routes {
		app.Bare(func(route *routing.Router, _ *config.Config) { e.Routes(route) })
	}
	app.Commands(e.Commands()...)
	app.Jobs(ProcessWebhook{})
	return nil
}

func envOf(env *config.Env) func(string) (string, bool) {
	return func(key string) (string, bool) {
		v, ok := env.Lookup(key)
		return v, ok && v != ""
	}
}

// From is the egypay manager installed on ctx's application by [Package].
func From(ctx context.Context) *Egypay { return laravel.ServicesOf[*Egypay](ctx) }

// LaravelQueue dispatches queued webhook processing on the application's queue.
type LaravelQueue struct{}

// DispatchWebhook implements JobDispatcher.
func (LaravelQueue) DispatchWebhook(ctx context.Context, job ProcessWebhook, name string) error {
	var err error
	if name == "" {
		_, err = queue.Dispatch(ctx, job)
	} else {
		_, err = queue.OnQueue(name).Dispatch(ctx, job)
	}
	return err
}
