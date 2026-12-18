package egypay

import (
	"context"
	"fmt"
	"strconv"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// An outbox row claimed this long ago by a worker that never finished is claimed again.
const outboxStaleSeconds = 300

// An outbox row that failed this many deliveries stops being retried.
const outboxMaxAttempts = 25

// outbox collects the outbox rows a transaction wrote, to deliver once it committed.
type outbox struct{ ids []int64 }

func (o *outbox) write(ctx context.Context, payment *store.PaymentTransaction, kind, dedupeKey string, payload map[string]any) error {
	id, inserted, err := store.InsertOutbox(ctx, payment.TenantID, payment.ID, kind, dedupeKey, payload)
	if err != nil {
		return err
	}
	if inserted {
		o.ids = append(o.ids, id)
	}
	return nil
}

func (o *outbox) statusChanged(ctx context.Context, payment *store.PaymentTransaction, from gateway.Status, source store.Source, refunded *gateway.Money, refundReference *string, history int64) error {
	var refundedMinor, reference any
	if refunded != nil {
		refundedMinor = refunded.Minor
	}
	if refundReference != nil {
		reference = *refundReference
	}
	payload := map[string]any{
		"from":             string(from),
		"to":               string(payment.Status),
		"source":           string(source),
		"refunded_minor":   refundedMinor,
		"refund_reference": reference,
	}
	if err := o.write(ctx, payment, "status_changed", "change:"+strconv.FormatInt(history, 10), payload); err != nil {
		return err
	}
	return o.mirror(ctx, payment, history)
}

func (o *outbox) mirror(ctx context.Context, payment *store.PaymentTransaction, history int64) error {
	if payment.BeneficiaryID == "" || payment.IsMirror() {
		return nil
	}
	return o.write(ctx, payment, "mirror", "mirror:"+strconv.FormatInt(history, 10),
		map[string]any{"beneficiary_id": payment.BeneficiaryID})
}

func (o *outbox) mismatch(ctx context.Context, payment *store.PaymentTransaction, u *update, history int64) error {
	var minor, currency any
	if u.amount != nil {
		minor = u.amount.Minor
		currency = string(u.amount.Currency)
	}
	return o.write(ctx, payment, "amount_mismatch", "mismatch:"+strconv.FormatInt(history, 10), map[string]any{
		"received_minor":    minor,
		"received_currency": currency,
		"reported_status":   string(u.status),
		"source":            string(u.source),
	})
}

func (o *outbox) review(ctx context.Context, payment *store.PaymentTransaction, reason string, history int64) error {
	return o.write(ctx, payment, "needs_review", "review:"+strconv.FormatInt(history, 10), map[string]any{"reason": reason})
}

// deliver delivers the rows a committed transaction wrote; a failed delivery stays pending for
// [Payments.DeliverOutbox]. Inside a caller's transaction the rows are delivered once it
// commits (and never when it rolls back, which removes them).
func (p *Payments) deliver(ctx context.Context, owner gateway.Owner, o outbox) {
	if len(o.ids) == 0 {
		return
	}
	if sctx := p.in(ctx, owner); db.InTransaction(sctx) {
		err := db.AfterCommit(sctx, func(committed context.Context) error {
			p.deliverNow(committed, owner, o)
			return nil
		})
		if err != nil {
			p.e.log().ErrorContext(ctx, "egypay could not defer an outbox delivery", "owner", owner.Key(), "error", err)
		}
		return
	}
	p.deliverNow(ctx, owner, o)
}

func (p *Payments) deliverNow(ctx context.Context, owner gateway.Owner, o outbox) {
	for _, id := range o.ids {
		if _, err := p.deliverOne(ctx, owner, id); err != nil {
			p.e.log().ErrorContext(ctx, "egypay could not deliver an outbox row", "owner", owner.Key(), "outbox", id, "error", err)
		}
	}
}

func (p *Payments) deliverOne(ctx context.Context, owner gateway.Owner, id int64) (bool, error) {
	sctx := p.in(ctx, owner)
	entry, err := store.ClaimOutbox(sctx, id, outboxStaleSeconds)
	if err != nil || entry == nil {
		return false, err
	}
	deliveryErr := p.dispatchEntry(ctx, entry)
	var message *string
	if deliveryErr != nil {
		text := deliveryErr.Error()
		message = &text
	}
	if err := store.FinishOutbox(sctx, id, message, outboxMaxAttempts); err != nil {
		return false, err
	}
	if deliveryErr != nil {
		p.e.log().WarnContext(ctx, "egypay outbox delivery failed; it will be retried", "outbox", id, "kind", entry.Kind, "error", deliveryErr)
	}
	return deliveryErr == nil, nil
}

func payloadText(payload map[string]any, key string) (string, bool) {
	text, ok := payload[key].(string)
	return text, ok
}

func payloadInt(payload map[string]any, key string) (int64, bool) {
	switch v := payload[key].(type) {
	case interface{ Int64() (int64, error) }:
		n, err := v.Int64()
		return n, err == nil
	case float64:
		return int64(v), true
	case int64:
		return v, true
	}
	return 0, false
}

func (p *Payments) dispatchEntry(ctx context.Context, entry *store.OutboxEntry) error {
	owner := gateway.Owner(entry.TenantID)
	sctx := p.in(ctx, owner)
	payload := entry.PayloadValue()
	payment, err := store.FindID(sctx, entry.PaymentTransactionID)
	if err != nil {
		return err
	}
	if payment == nil {
		return gateway.ErrNotFound(fmt.Sprintf("payment #%d", entry.PaymentTransactionID))
	}
	events := pending{}
	switch entry.Kind {
	case "status_changed":
		from := payment.Status
		if text, ok := payloadText(payload, "from"); ok {
			if s, err := gateway.ParseStatus(text); err == nil {
				from = s
			}
		}
		if text, ok := payloadText(payload, "to"); ok {
			if s, err := gateway.ParseStatus(text); err == nil {
				// The event describes this change, even if the payment moved on since.
				payment.Status = s
			}
		}
		source := store.SourceManual
		if text, ok := payloadText(payload, "source"); ok {
			if s, ok := store.ParseSource(text); ok {
				source = s
			}
		}
		var refunded *gateway.Money
		if minor, ok := payloadInt(payload, "refunded_minor"); ok {
			m := gateway.NewMoney(minor, payment.Amount.Currency)
			refunded = &m
		}
		var refund *store.PaymentRefund
		if reference, ok := payloadText(payload, "refund_reference"); ok {
			if refund, err = store.FindRefund(sctx, entry.TenantID, reference); err != nil {
				return err
			}
		}
		events.statusChanged(payment, from, source, refunded, refund)
	case "amount_mismatch":
		var received *gateway.Money
		minor, okMinor := payloadInt(payload, "received_minor")
		code, okCode := payloadText(payload, "received_currency")
		if okMinor && okCode {
			currency, err := gateway.ParseCurrency(code)
			if err != nil {
				return err
			}
			m := gateway.NewMoney(minor, currency)
			received = &m
		}
		reported := gateway.StatusPending
		if text, ok := payloadText(payload, "reported_status"); ok {
			if s, err := gateway.ParseStatus(text); err == nil {
				reported = s
			}
		}
		source := store.SourceWebhook
		if text, ok := payloadText(payload, "source"); ok {
			if s, ok := store.ParseSource(text); ok {
				source = s
			}
		}
		events = append(events, AmountMismatch{Payment: payment, Expected: payment.Amount, Received: received, ReportedStatus: reported, Source: source})
	case "needs_review":
		reason, _ := payloadText(payload, "reason")
		events = append(events, PaymentNeedsReview{Payment: payment, Reason: reason})
	case "mirror":
		return p.syncMirror(ctx, payment)
	default:
		p.e.log().WarnContext(ctx, "egypay skipped an unknown outbox row", "kind", entry.Kind)
		return nil
	}
	return listenerError(events.dispatch(WithTenant(ctx, owner.Key()), p.e))
}

// syncMirror copies a payment the central application collected on a tenant's behalf into the
// tenant's records (the tenant sees it, and its events, as its own).
func (p *Payments) syncMirror(ctx context.Context, central *store.PaymentTransaction) error {
	if central.BeneficiaryID == "" {
		return nil
	}
	tenant := gateway.Owner(central.BeneficiaryID)
	tctx := p.in(ctx, tenant)
	mirror, err := store.FindMirror(tctx, tenant.Key(), central.Reference)
	if err != nil {
		return err
	}
	if mirror == nil {
		if err := store.InsertMirror(tctx, tenant.Key(), central); err != nil {
			return err
		}
		if mirror, err = store.FindMirror(tctx, tenant.Key(), central.Reference); err != nil {
			return err
		}
		if mirror == nil {
			return gateway.ErrNotFound("mirror of `" + central.Reference + "`")
		}
	}
	u := statusUpdate(central.Status, store.SourceMirror)
	refunded := central.Refunded
	u.refunded = &refunded
	u.transactionID = central.TransactionID
	u.providerReference = central.ProviderReference
	u.method = central.Method
	note := "collected by the central application as " + central.Reference
	u.note = &note
	_, err = p.apply(ctx, tenant, mirror.ID, u)
	return err
}

// DeliverOutbox delivers the service owner's events whose delivery failed (rows last touched
// more than olderThan ago, at most limit); it returns how many rows it tried and delivered.
func (p *Payments) DeliverOutbox(ctx context.Context, olderThan time.Duration, limit int) (tried, delivered int, err error) {
	owner := p.Owner(ctx)
	before := store.Now(ctx).Add(-olderThan)
	tenant := owner.Key()
	rows, err := store.PendingOutbox(p.in(ctx, owner), &tenant, before, limit)
	if err != nil {
		return 0, 0, err
	}
	for _, row := range rows {
		if ok, _ := p.deliverOne(ctx, owner, row.ID); ok {
			delivered++
		}
	}
	return len(rows), delivered, nil
}
