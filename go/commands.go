package egypay

import (
	"context"
	"flag"
	"fmt"
	"slices"
	"strings"
	"time"

	laravel "go.laravel.com"
	"go.laravel.com/console"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Commands are egypay's console commands on e: egypay:drivers, egypay:reconcile,
// egypay:webhooks:retry and egypay:outbox.
func (e *Egypay) Commands() []laravel.Command {
	return []laravel.Command{
		&DriversCommand{egypay: e},
		&ReconcileCommand{egypay: e},
		&RetryWebhooksCommand{egypay: e},
		&DeliverOutboxCommand{egypay: e},
		&SimulateRoutingCommand{egypay: e},
		&ValidateRoutingCommand{egypay: e},
		&ExportRoutingCommand{egypay: e},
	}
}

// tenantList is a repeatable --tenant flag.
type tenantList []string

func (l *tenantList) String() string     { return strings.Join(*l, ",") }
func (l *tenantList) Set(v string) error { *l = append(*l, v); return nil }

// ScopeSelection picks the owners a command runs for: the central application (default),
// --tenant (repeatable, plus --central to include the central application) or --all-tenants.
type ScopeSelection struct {
	Tenants    []string
	AllTenants bool
	Central    bool
}

func (s *ScopeSelection) flags(flags *flag.FlagSet) {
	flags.Var((*tenantList)(&s.Tenants), "tenant", "Run for this tenant `ID` (repeatable)")
	flags.BoolVar(&s.AllTenants, "all-tenants", false, "Run for every tenant and the central application")
	flags.BoolVar(&s.Central, "central", false, "With --tenant, also run for the central application")
}

// Keys are the owners' keys ("" is the central application).
func (s *ScopeSelection) Keys(ctx context.Context, e *Egypay) ([]string, error) {
	if s.AllTenants {
		tenants := e.Tenancy()
		if tenants == nil {
			return nil, gateway.ErrConfig("--all-tenants needs tenancy")
		}
		keys, err := tenants.Tenants(ctx)
		if err != nil {
			return nil, gateway.ErrFramework("%v", err)
		}
		keys = slices.Clone(keys)
		slices.Sort(keys)
		return append(keys, ""), nil
	}
	if len(s.Tenants) == 0 {
		return []string{""}, nil
	}
	keys := slices.Clone(s.Tenants)
	if s.Central {
		keys = append(keys, "")
	}
	return keys, nil
}

func scopeLabel(key string) string {
	if key == "" {
		return "central"
	}
	return "tenant " + key
}

// in is the payment service and context of one owner.
func (e *Egypay) in(ctx context.Context, key string) (context.Context, *Payments) {
	return WithTenant(ctx, key), e.Payments().Scope(scopeOfOwner(gateway.Owner(key)))
}

func clampMinutes(minutes uint64) time.Duration {
	return time.Duration(min(minutes, 52_560_000)) * time.Minute
}

func failed(count int) error {
	if count > 0 {
		return console.Exit(1)
	}
	return nil
}

// DriversCommand lists the gateways, whether each is configured and what it can do.
type DriversCommand struct{ egypay *Egypay }

// Name implements laravel.Command.
func (*DriversCommand) Name() string { return "egypay:drivers" }

// Description implements laravel.Command.
func (*DriversCommand) Description() string {
	return "List the payment gateways, their configuration and capabilities"
}

// Run implements laravel.Command.
func (c *DriversCommand) Run(ctx context.Context, out *console.Console) error {
	e := c.egypay
	names := e.config.DriverNames()
	for _, name := range e.Names() {
		if !slices.Contains(names, name) {
			names = append(names, name)
		}
	}
	slices.Sort(names)
	owner := CurrentOwner(ctx)
	rows := [][]string{}
	for _, name := range names {
		driver, err := e.DriverFor(ctx, owner, name)
		if err != nil {
			continue
		}
		caps := driver.Capabilities()
		missing := driver.Gateway().ConfigKeys().Missing(driver.Config())
		configured := "yes"
		if len(missing) > 0 {
			configured = "no (missing " + strings.Join(missing, ", ") + ")"
		}
		if !driver.Config().IsEnabled() {
			configured += ", disabled"
		}
		operations := make([]string, 0, len(caps.Operations))
		for _, op := range caps.Operations {
			operations = append(operations, string(op))
		}
		proof := "inquiry"
		if caps.SignatureCoversOutcome {
			proof = "signature"
		}
		rows = append(rows, []string{name, driver.Config().Driver, string(driver.Config().Mode), configured,
			strings.Join(operations, ", "), strings.Join(caps.Methods, ", "), proof})
	}
	out.Table([]string{"Name", "Driver", "Mode", "Configured", "Operations", "Methods", "Webhook proof"}, rows)
	out.Info("default driver: " + e.config.Default)
	return nil
}

// ReconcileCommand inquires open payments untouched for a while.
type ReconcileCommand struct {
	egypay    *Egypay
	olderThan uint64
	limit     int
	scope     ScopeSelection
}

// Name implements laravel.Command.
func (*ReconcileCommand) Name() string { return "egypay:reconcile" }

// Description implements laravel.Command.
func (*ReconcileCommand) Description() string {
	return "Inquire open payments the provider never confirmed"
}

// Flags implements the command's flags.
func (c *ReconcileCommand) Flags(flags *flag.FlagSet) {
	flags.Uint64Var(&c.olderThan, "older-than", 0, "Only payments untouched for this many `MINUTES` (default EGYPAY_RECONCILE_AFTER)")
	flags.IntVar(&c.limit, "limit", 500, "At most this many payments per owner")
	c.scope.flags(flags)
}

// Run implements laravel.Command.
func (c *ReconcileCommand) Run(ctx context.Context, out *console.Console) error {
	keys, err := c.scope.Keys(ctx, c.egypay)
	if err != nil {
		return err
	}
	minutes := c.olderThan
	if minutes == 0 {
		minutes = c.egypay.config.ReconcileAfter
	}
	failures := 0
	for _, key := range keys {
		octx, payments := c.egypay.in(ctx, key)
		report, err := payments.Reconcile(octx, clampMinutes(minutes), c.limit)
		if err != nil {
			out.Error(fmt.Sprintf("%s: %v", scopeLabel(key), err))
			failures++
			continue
		}
		out.Linef("%s: %d checked, %d changed, %d failed", scopeLabel(key), report.Checked, report.Changed, len(report.Failed))
		for _, f := range report.Failed {
			out.Warn(f.Reference + ": " + f.Error)
		}
		failures += len(report.Failed)
	}
	return failed(failures)
}

// RetryWebhooksCommand processes again webhooks whose processing failed.
type RetryWebhooksCommand struct {
	egypay      *Egypay
	olderThan   uint64
	limit       int
	maxAttempts int64
	scope       ScopeSelection
}

// Name implements laravel.Command.
func (*RetryWebhooksCommand) Name() string { return "egypay:webhooks:retry" }

// Description implements laravel.Command.
func (*RetryWebhooksCommand) Description() string {
	return "Process again the stored webhooks whose processing failed"
}

// Flags implements the command's flags.
func (c *RetryWebhooksCommand) Flags(flags *flag.FlagSet) {
	flags.Uint64Var(&c.olderThan, "older-than", 1, "Only webhooks last tried this many `MINUTES` ago")
	flags.IntVar(&c.limit, "limit", 500, "At most this many webhooks per owner")
	flags.Int64Var(&c.maxAttempts, "max-attempts", 20, "Skip webhooks tried this many times")
	c.scope.flags(flags)
}

// Run implements laravel.Command.
func (c *RetryWebhooksCommand) Run(ctx context.Context, out *console.Console) error {
	keys, err := c.scope.Keys(ctx, c.egypay)
	if err != nil {
		return err
	}
	failures := 0
	for _, key := range keys {
		octx, payments := c.egypay.in(ctx, key)
		retried, succeeded, err := payments.RetryWebhooks(octx, clampMinutes(c.olderThan), c.limit, c.maxAttempts)
		if err != nil {
			out.Error(fmt.Sprintf("%s: %v", scopeLabel(key), err))
			failures++
			continue
		}
		out.Linef("%s: %d retried, %d processed", scopeLabel(key), retried, succeeded)
		failures += retried - succeeded
	}
	return failed(failures)
}

// DeliverOutboxCommand delivers events whose delivery failed.
type DeliverOutboxCommand struct {
	egypay    *Egypay
	olderThan uint64
	limit     int
	scope     ScopeSelection
}

// Name implements laravel.Command.
func (*DeliverOutboxCommand) Name() string { return "egypay:outbox" }

// Description implements laravel.Command.
func (*DeliverOutboxCommand) Description() string {
	return "Deliver the payment events whose delivery failed"
}

// Flags implements the command's flags.
func (c *DeliverOutboxCommand) Flags(flags *flag.FlagSet) {
	flags.Uint64Var(&c.olderThan, "older-than", 1, "Only events last tried this many `MINUTES` ago")
	flags.IntVar(&c.limit, "limit", 500, "At most this many events per owner")
	c.scope.flags(flags)
}

// Run implements laravel.Command.
func (c *DeliverOutboxCommand) Run(ctx context.Context, out *console.Console) error {
	keys, err := c.scope.Keys(ctx, c.egypay)
	if err != nil {
		return err
	}
	failures := 0
	for _, key := range keys {
		octx, payments := c.egypay.in(ctx, key)
		tried, delivered, err := payments.DeliverOutbox(octx, clampMinutes(c.olderThan), c.limit)
		if err != nil {
			out.Error(fmt.Sprintf("%s: %v", scopeLabel(key), err))
			failures++
			continue
		}
		out.Linef("%s: %d pending, %d delivered", scopeLabel(key), tried, delivered)
		failures += tried - delivered
	}
	return failed(failures)
}
