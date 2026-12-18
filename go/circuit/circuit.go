// Package circuit is the per-(owner, gateway) circuit breaker: threshold consecutive outages
// (transport failures and server errors, gateway.Error.IsOutage) open the circuit for the
// cooldown; while open the gateway is skipped without a request. After the cooldown one request
// is let through (half open); a success closes the circuit, a failure opens it again. A refusal
// (bad request, declined) says nothing about the gateway's health and resets the count. State is
// per process.
//
// The time comes from gateway.Now(ctx), so a test (or a conformance vector) can freeze or move it.
package circuit

import (
	"context"
	"log/slog"
	"sync"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

type key struct{ owner, gateway string }

type state struct {
	failures  uint32
	openUntil *time.Time
}

// Breaker is a circuit breaker; the zero threshold disables it. It is safe for concurrent use.
type Breaker struct {
	threshold uint32
	cooldown  time.Duration
	mu        sync.Mutex
	states    map[key]*state
}

// New is a breaker that opens after threshold consecutive outages for cooldown; threshold 0
// disables it.
func New(threshold uint32, cooldown time.Duration) *Breaker {
	return &Breaker{threshold: threshold, cooldown: cooldown, states: map[key]*state{}}
}

// Threshold is the number of consecutive outages that opens a circuit.
func (b *Breaker) Threshold() uint32 { return b.threshold }

// Cooldown is how long a circuit stays open.
func (b *Breaker) Cooldown() time.Duration { return b.cooldown }

// IsClosed reports whether gateway of owner (a tenant id key, "" = central) may be called now.
// The first call after the cooldown half-opens the circuit: it is let through, and its recorded
// outcome decides.
func (b *Breaker) IsClosed(ctx context.Context, owner, gatewayName string) bool {
	if b.threshold == 0 {
		return true
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	s, ok := b.states[key{owner, gatewayName}]
	if !ok || s.openUntil == nil {
		return true
	}
	if gateway.Now(ctx).Before(*s.openUntil) {
		return false
	}
	// Half open: let one request through; its outcome decides.
	s.openUntil = nil
	s.failures = b.threshold - 1
	return true
}

// Record records the outcome of a call: nil is a success.
func (b *Breaker) Record(ctx context.Context, owner, gatewayName string, outcome error) {
	if b.threshold == 0 {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	k := key{owner, gatewayName}
	if outcome == nil || !gateway.AsError(outcome).IsOutage() {
		// A success closes it; a refusal says nothing about the gateway's health.
		delete(b.states, k)
		return
	}
	s, ok := b.states[k]
	if !ok {
		s = &state{}
		b.states[k] = s
	}
	if s.failures < ^uint32(0) {
		s.failures++
	}
	if s.failures >= b.threshold {
		until := gateway.Now(ctx).Add(b.cooldown)
		s.openUntil = &until
		slog.WarnContext(ctx, "egypay opened the gateway's circuit", "gateway", gatewayName, "owner", owner)
	}
}

// Reset closes every circuit (tests, an operator override).
func (b *Breaker) Reset() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.states = map[key]*state{}
}
