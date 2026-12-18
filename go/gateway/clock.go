package gateway

import (
	"context"
	"time"
)

type clockKey struct{}

// Clock returns the current time.
type Clock func() time.Time

var appClock func(ctx context.Context) (time.Time, bool)

// SetAppClock installs the framework's clock reader (egypay's Laravel package sets it to
// go.laravel.com/date.Now so tests can move the time). It is called once at registration.
func SetAppClock(read func(ctx context.Context) (time.Time, bool)) { appClock = read }

// WithClock returns a ctx whose Now is clock (tests).
func WithClock(ctx context.Context, clock Clock) context.Context {
	return context.WithValue(ctx, clockKey{}, clock)
}

// WithTime freezes Now at t.
func WithTime(ctx context.Context, t time.Time) context.Context {
	return WithClock(ctx, func() time.Time { return t })
}

// Now is the current time (UTC): a clock installed with WithClock, else the application's
// clock, else the system clock.
func Now(ctx context.Context) time.Time {
	if clock, ok := ctx.Value(clockKey{}).(Clock); ok {
		return clock().UTC()
	}
	if appClock != nil {
		if t, ok := appClock(ctx); ok {
			return t.UTC()
		}
	}
	return time.Now().UTC()
}
