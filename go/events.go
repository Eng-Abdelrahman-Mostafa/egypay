package egypay

import (
	"context"
	"errors"
	"fmt"

	"go.laravel.com/event"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// Dispatcher receives egypay's events. Dispatch runs every listener for the event; a returned
// error makes the outbox deliver the event again later.
type Dispatcher interface {
	Dispatch(ctx context.Context, event any) error
}

// DispatcherFunc adapts a function to Dispatcher.
type DispatcherFunc func(ctx context.Context, event any) error

// Dispatch implements Dispatcher.
func (f DispatcherFunc) Dispatch(ctx context.Context, event any) error { return f(ctx, event) }

// LaravelEvents dispatches through the application's event dispatcher (event.Dispatch). A
// listener that panics, or a context that carries no application, is reported as an error, so
// the outbox keeps the event for redelivery.
type LaravelEvents struct{}

// Dispatch implements Dispatcher.
func (LaravelEvents) Dispatch(ctx context.Context, e any) (err error) {
	defer func() {
		if recovered := recover(); recovered != nil {
			err = gateway.ErrFramework("dispatching %T failed: %v", e, recovered)
		}
	}()
	return event.Dispatch(ctx, e)
}

// EventDispatcher dispatches through a standalone *event.Dispatcher.
func EventDispatcher(d *event.Dispatcher) Dispatcher {
	return DispatcherFunc(func(ctx context.Context, e any) error { return d.Dispatch(ctx, e) })
}

// PaymentSucceeded: a payment became paid.
type PaymentSucceeded struct{ Payment *store.PaymentTransaction }

// PaymentAuthorized: a payment was authorized (to capture later).
type PaymentAuthorized struct{ Payment *store.PaymentTransaction }

// PaymentFailed: a payment failed.
type PaymentFailed struct{ Payment *store.PaymentTransaction }

// PaymentExpired: a payment expired unpaid.
type PaymentExpired struct{ Payment *store.PaymentTransaction }

// PaymentCancelled: a payment was cancelled.
type PaymentCancelled struct{ Payment *store.PaymentTransaction }

// PaymentVoided: a payment was voided.
type PaymentVoided struct{ Payment *store.PaymentTransaction }

// PaymentRefunded: (part of) a payment was refunded. Amount is what this change refunded (nil
// when unknown); Refund is egypay's refund row when the refund was made through egypay.
type PaymentRefunded struct {
	Payment *store.PaymentTransaction
	Amount  *gateway.Money
	Refund  *store.PaymentRefund
}

// PaymentStatusChanged: a payment moved from one status to another.
type PaymentStatusChanged struct {
	Payment *store.PaymentTransaction
	From    gateway.Status
	To      gateway.Status
	Source  store.Source
}

// AmountMismatch: the provider reported a settlement whose amount or currency differs from the
// payment's (or no amount); the payment was not settled.
type AmountMismatch struct {
	Payment        *store.PaymentTransaction
	Expected       gateway.Money
	Received       *gateway.Money
	ReportedStatus gateway.Status
	Source         store.Source
}

// PaymentNeedsReview: a payment needs a person to look at it (paid twice, paid after failing…).
type PaymentNeedsReview struct {
	Payment *store.PaymentTransaction
	Reason  string
}

// PaymentDisputed: the provider reported a dispute (chargeback) on a payment.
type PaymentDisputed struct {
	Payment *store.PaymentTransaction
	Dispute gateway.Dispute
	Amount  *gateway.Money
}

// WebhookReceived: a verified webhook was stored (Duplicate when its event was received before).
type WebhookReceived struct {
	Provider  string
	TenantID  string
	Event     *gateway.WebhookEvent
	Duplicate bool
}

// WebhookRejected: a webhook was refused (bad or missing signature, stale, unknown driver…).
type WebhookRejected struct {
	Provider string
	TenantID string
	Reason   string
	Status   int
}

// pending collects events during a transaction, to dispatch after it committed.
type pending []any

func (p *pending) statusChanged(payment *store.PaymentTransaction, from gateway.Status, source store.Source, refunded *gateway.Money, refund *store.PaymentRefund) {
	switch payment.Status {
	case gateway.StatusPaid:
		*p = append(*p, PaymentSucceeded{Payment: payment})
	case gateway.StatusAuthorized:
		*p = append(*p, PaymentAuthorized{Payment: payment})
	case gateway.StatusFailed:
		*p = append(*p, PaymentFailed{Payment: payment})
	case gateway.StatusExpired:
		*p = append(*p, PaymentExpired{Payment: payment})
	case gateway.StatusCancelled:
		*p = append(*p, PaymentCancelled{Payment: payment})
	case gateway.StatusVoided:
		*p = append(*p, PaymentVoided{Payment: payment})
	case gateway.StatusRefunded, gateway.StatusPartiallyRefunded:
		*p = append(*p, PaymentRefunded{Payment: payment, Amount: refunded, Refund: refund})
	}
	if from == payment.Status {
		return
	}
	*p = append(*p, PaymentStatusChanged{Payment: payment, From: from, To: payment.Status, Source: source})
}

// dispatch sends every event and returns the first listener error (every event is tried).
func (p pending) dispatch(ctx context.Context, e *Egypay) error {
	var first error
	for _, ev := range p {
		if err := e.Dispatch(ctx, ev); err != nil {
			e.log().ErrorContext(ctx, "an egypay event listener failed", "error", err)
			if first == nil {
				first = err
			}
		}
	}
	return first
}

// dispatchLogged sends an event, logging a listener's error.
func (e *Egypay) dispatchLogged(ctx context.Context, ev any) {
	if err := e.Dispatch(ctx, ev); err != nil {
		e.log().ErrorContext(ctx, "an egypay event listener failed", "error", err)
	}
}

func listenerError(err error) error {
	if err == nil {
		return nil
	}
	var ge *gateway.Error
	if errors.As(err, &ge) {
		return err
	}
	return gateway.ErrFramework("an event listener failed: %s", fmt.Sprint(err))
}

func driverConfigKeys(name string) gateway.ConfigKeys { return drivers.ConfigKeys(name) }
