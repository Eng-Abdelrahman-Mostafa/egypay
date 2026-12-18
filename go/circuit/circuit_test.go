package circuit

import (
	"context"
	"testing"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

func TestOpensAfterOutagesAndHalfOpensAfterTheCooldown(t *testing.T) {
	now := time.Date(2026, 12, 18, 12, 0, 0, 0, time.UTC)
	ctx := gateway.WithClock(context.Background(), func() time.Time { return now })
	breaker := New(2, 30*time.Millisecond)
	outage := gateway.ErrTimedOut("x")
	refusal := gateway.ErrInvalidRequest("bad")
	breaker.Record(ctx, "", "x", outage)
	if !breaker.IsClosed(ctx, "", "x") {
		t.Fatal("one outage")
	}
	breaker.Record(ctx, "", "x", outage)
	if breaker.IsClosed(ctx, "", "x") {
		t.Fatal("two outages")
	}
	if !breaker.IsClosed(ctx, "7", "x") {
		t.Fatal("per owner")
	}
	now = now.Add(40 * time.Millisecond)
	if !breaker.IsClosed(ctx, "", "x") {
		t.Fatal("half open")
	}
	breaker.Record(ctx, "", "x", outage)
	if breaker.IsClosed(ctx, "", "x") {
		t.Fatal("one more outage reopens it")
	}
	breaker.Reset()
	breaker.Record(ctx, "", "x", refusal)
	breaker.Record(ctx, "", "x", refusal)
	if !breaker.IsClosed(ctx, "", "x") {
		t.Fatal("refusals don't count")
	}
	breaker.Record(ctx, "", "x", outage)
	breaker.Record(ctx, "", "x", nil)
	breaker.Record(ctx, "", "x", outage)
	if !breaker.IsClosed(ctx, "", "x") {
		t.Fatal("a success resets the count")
	}
	off := New(0, time.Second)
	off.Record(ctx, "", "x", outage)
	if !off.IsClosed(ctx, "", "x") {
		t.Fatal("disabled")
	}
}
