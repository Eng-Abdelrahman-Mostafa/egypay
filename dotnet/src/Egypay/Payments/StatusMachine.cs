using Egypay.Gateway;
using Egypay.Outbox;
using Egypay.Store;

namespace Egypay.Payments;

/// <summary>
/// Applies an update to a payment under its row lock: the forward-only status machine, the
/// amount check, refund totals, timestamps, history and outbox rows.
/// </summary>
public static class StatusMachine
{
    private static string TimestampColumn(PaymentStatus status) => status switch
    {
        PaymentStatus.Authorized => "authorized_at",
        PaymentStatus.Paid => "paid_at",
        PaymentStatus.Failed => "failed_at",
        PaymentStatus.Refunded or PaymentStatus.PartiallyRefunded => "refunded_at",
        PaymentStatus.Voided => "voided_at",
        PaymentStatus.Expired => "expired_at",
        PaymentStatus.Cancelled => "cancelled_at",
        _ => "",
    };

    /// <summary>Refunded or partially refunded, by the refunded total.</summary>
    public static PaymentStatus RefundStatus(long refunded, long amount) =>
        refunded >= amount ? PaymentStatus.Refunded : PaymentStatus.PartiallyRefunded;

    private static string AmountProblem(PaymentTransaction current, Update u, bool settles)
    {
        if (!settles)
        {
            return "";
        }
        var checkedSource = u.Source is Sources.Webhook or Sources.Inquiry or Sources.Checkout;
        if (u.Amount is not { } amount)
        {
            return checkedSource ? $"amount missing: the provider reported {u.Status.Wire()} without an amount" : "";
        }
        var ok = amount.Currency == current.Amount.Currency;
        if (ok)
        {
            ok = u.Policy == AmountPolicy.AtLeast ? amount.Minor >= current.Amount.Minor : amount.Minor == current.Amount.Minor;
        }
        if (ok)
        {
            return "";
        }
        var atLeast = u.Policy == AmountPolicy.AtLeast ? "at least " : "";
        return $"amount mismatch: expected {atLeast}{current.Amount.Decimal} {current.Amount.Currency}, " +
            $"provider reported {amount.Decimal} {amount.Currency} as {u.Status.Wire()}";
    }

    /// <summary>An ISO 3166-1 alpha-2 code upper-cased ('' when it isn't one).</summary>
    public static string NormalizeCountry(string value)
    {
        var code = value.Trim().ToUpperInvariant();
        return code.Length == 2 && char.IsAsciiLetterUpper(code[0]) && char.IsAsciiLetterUpper(code[1]) ? code : "";
    }

    /// <summary>Apply u to payment id; call it inside a transaction.</summary>
    public static async Task<(Applied Result, OutboxRows Rows)> ApplyLockedAsync(Ctx ctx, long id, Update u, IPaymentHooks hooks)
    {
        var o = new OutboxRows();
        var current = await PaymentStore.LockAsync(ctx, id);
        async Task<PaymentTransaction> Reload() =>
            await PaymentStore.FindIdAsync(ctx, id) ?? throw Errors.NotFound($"payment #{id}");
        var from = current.Status;

        // Settling needs the provider's amount and currency to match the stored ones.
        var settles = u.Status is PaymentStatus.Paid or PaymentStatus.Authorized && current.Status.CanTransitionTo(u.Status);
        var problem = AmountProblem(current, u, settles);
        if (problem.Length > 0)
        {
            await PaymentStore.UpdateAsync(ctx, id, new Values { ["last_error"] = problem });
            var h = await PaymentStore.RecordEventAsync(ctx, id, from, current.Status, u.Source, u.RawStatus, problem, u.Payload);
            var p = await Reload();
            await o.MismatchAsync(ctx, p, u, h);
            return (new Applied(p, false, true), o);
        }

        var values = new Values();
        var touched = false;
        var now = ctx.Now();
        if (current.ProviderReference is null && !string.IsNullOrEmpty(u.ProviderReference))
        {
            values["provider_reference"] = u.ProviderReference;
            touched = true;
        }
        if (!string.IsNullOrEmpty(u.TransactionId) && current.TransactionId != u.TransactionId &&
            (current.TransactionId is null || (u.Status is PaymentStatus.Paid or PaymentStatus.Authorized && !current.Status.IsPaid())))
        {
            values["transaction_id"] = u.TransactionId;
            touched = true;
        }

        // Refund totals reported by the provider (refunds made outside egypay, or inquiries).
        var target = u.Status;
        var refunded = current.Refunded.Minor;
        if (u.Refunded is { } r && r.Currency == current.Amount.Currency && r.Minor > current.Refunded.Minor)
        {
            refunded = Math.Min(r.Minor, current.Amount.Minor);
        }
        else if (u.Status == PaymentStatus.Refunded)
        {
            if (current.Refunded.Minor == 0)
            {
                // Refunded outside egypay with no total reported: the provider says all of it.
                refunded = current.Amount.Minor;
            }
            else
            {
                // Some providers flag any refund as "refunded": the stored total stands.
                target = RefundStatus(current.Refunded.Minor, current.Amount.Minor);
            }
        }
        var refundDelta = refunded - current.Refunded.Minor;
        var refundProgress = refundDelta > 0 && (current.Status.IsPaid() || u.Status.IsPaid());
        if (refundProgress)
        {
            target = RefundStatus(refunded, current.Amount.Minor);
            values["refunded_minor"] = refunded;
            values["refunded_at"] = now;
            touched = true;
        }

        var transition = current.Status.CanTransitionTo(target);
        var review = "";
        if (transition)
        {
            values["status"] = target.Wire();
            var column = TimestampColumn(target);
            if (column.Length > 0 && column != "refunded_at")
            {
                values[column] = now;
            }
            if (u.Method is { } method)
            {
                values["method"] = StoredJson.Text(method.ToJson());
            }
            if (settles && u.Amount is { } paid)
            {
                values["paid_minor"] = paid.Minor;
            }
            if (target == PaymentStatus.Paid && current.Status is PaymentStatus.Failed or PaymentStatus.Expired or PaymentStatus.Cancelled)
            {
                review = $"paid after it was {current.Status.Wire()}: the customer may have paid twice";
            }
            touched = true;
        }
        if ((transition || touched) && u.RawStatus is not null)
        {
            values["raw_status"] = u.RawStatus;
        }
        if (touched && !await PaymentStore.UpdateIfStatusAsync(ctx, id, current.Status, values))
        {
            // Another writer changed the status between the read and this write: its change stands.
            return (new Applied(await Reload(), false, false), o);
        }

        // What the provider reports about the payer and the settlement, kept once.
        var extra = new Values();
        if (current.PayerCountry is null && u.PayerCountry is not null)
        {
            var country = NormalizeCountry(u.PayerCountry);
            if (country.Length > 0)
            {
                extra["payer_country"] = country;
            }
        }
        if (current.Settled is null && u.Settled is { } settled)
        {
            extra["settled_minor"] = settled.Minor;
            extra["settled_currency"] = settled.Currency;
        }
        if (current.CustomerPaid is null && u.CustomerPaid is { } customerPaid)
        {
            extra["customer_paid_minor"] = customerPaid.Minor;
            extra["customer_paid_currency"] = customerPaid.Currency;
        }
        if (extra.Count > 0)
        {
            await PaymentStore.UpdateAsync(ctx, id, extra);
        }
        review = await hooks.IntentReviewAsync(ctx, current, u, transition, target, review);
        if (review.Length > 0)
        {
            await PaymentStore.FlagReviewAsync(ctx, id, review);
        }

        long history = 0;
        var recorded = false;
        if (transition || refundProgress)
        {
            var to = transition ? target : current.Status;
            string? note = (u.Note, review) switch
            {
                ({ } n, { Length: > 0 }) => n + "; " + review,
                ({ } n, _) => n,
                (null, { Length: > 0 }) => review,
                _ => null,
            };
            history = await PaymentStore.RecordEventAsync(ctx, id, from, to, u.Source, u.RawStatus, note, u.Payload);
            recorded = true;
        }
        var payment = await Reload();
        if (recorded)
        {
            Money? amount = refundDelta > 0 ? new Money(refundDelta, current.Amount.Currency) : null;
            await o.StatusChangedAsync(ctx, payment, current.Status, u.Source, amount, null, history);
            if (review.Length > 0)
            {
                await o.ReviewAsync(ctx, payment, review, history);
            }
        }
        else if (review.Length > 0)
        {
            // Flagged without a status change: the history records why, and the review is announced.
            history = await PaymentStore.RecordEventAsync(ctx, id, from, current.Status, u.Source, u.RawStatus, review, u.Payload);
            await o.ReviewAsync(ctx, payment, review, history);
        }
        return (new Applied(payment, transition, false), o);
    }
}
