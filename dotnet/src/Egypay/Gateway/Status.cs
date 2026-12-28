namespace Egypay.Gateway;

/// <summary>A payment's status (R5).</summary>
public enum PaymentStatus
{
    Pending,
    RequiresAction,
    Authorized,
    Paid,
    PartiallyRefunded,
    Refunded,
    Voided,
    Failed,
    Expired,
    Cancelled,
}

/// <summary>Status names, flags and the transition table.</summary>
public static class Statuses
{
    /// <summary>Every status, in the specification's order.</summary>
    public static readonly IReadOnlyList<PaymentStatus> All = Enum.GetValues<PaymentStatus>();

    /// <summary>The stored, lower-case name.</summary>
    public static string Wire(this PaymentStatus s) => s switch
    {
        PaymentStatus.Pending => "pending",
        PaymentStatus.RequiresAction => "requires_action",
        PaymentStatus.Authorized => "authorized",
        PaymentStatus.Paid => "paid",
        PaymentStatus.PartiallyRefunded => "partially_refunded",
        PaymentStatus.Refunded => "refunded",
        PaymentStatus.Voided => "voided",
        PaymentStatus.Failed => "failed",
        PaymentStatus.Expired => "expired",
        PaymentStatus.Cancelled => "cancelled",
        _ => throw new ArgumentOutOfRangeException(nameof(s)),
    };

    /// <summary>Parse a status name, or invalid_request.</summary>
    public static PaymentStatus Parse(string value) =>
        TryParse(value) ?? throw Errors.InvalidRequest($"`{value}` is not a payment status");

    /// <summary>Parse a status name, or null.</summary>
    public static PaymentStatus? TryParse(string? value)
    {
        foreach (var s in All)
        {
            if (s.Wire() == value)
            {
                return s;
            }
        }
        return null;
    }

    /// <summary>Paid, partially refunded or refunded: money arrived.</summary>
    public static bool IsPaid(this PaymentStatus s) =>
        s is PaymentStatus.Paid or PaymentStatus.PartiallyRefunded or PaymentStatus.Refunded;

    /// <summary>Pending, requires action or authorized.</summary>
    public static bool IsOpen(this PaymentStatus s) =>
        s is PaymentStatus.Pending or PaymentStatus.RequiresAction or PaymentStatus.Authorized;

    /// <summary>Failed, expired, cancelled or voided.</summary>
    public static bool IsUnsuccessful(this PaymentStatus s) =>
        s is PaymentStatus.Failed or PaymentStatus.Expired or PaymentStatus.Cancelled or PaymentStatus.Voided;

    private static int Rank(PaymentStatus s) => s switch
    {
        PaymentStatus.Pending => 0,
        PaymentStatus.RequiresAction => 1,
        PaymentStatus.Authorized => 2,
        PaymentStatus.Failed or PaymentStatus.Expired or PaymentStatus.Cancelled => 3,
        PaymentStatus.Paid => 4,
        PaymentStatus.PartiallyRefunded => 5,
        _ => 6,
    };

    /// <summary>Whether a payment may move from one status to another (forward only, R5).</summary>
    public static bool CanTransitionTo(this PaymentStatus from, PaymentStatus to)
    {
        if (from == to)
        {
            return false;
        }
        return from switch
        {
            PaymentStatus.Refunded or PaymentStatus.Voided => false,
            PaymentStatus.Failed or PaymentStatus.Expired or PaymentStatus.Cancelled =>
                to is PaymentStatus.Authorized or PaymentStatus.Paid,
            PaymentStatus.Paid or PaymentStatus.PartiallyRefunded =>
                to is PaymentStatus.PartiallyRefunded or PaymentStatus.Refunded or PaymentStatus.Voided,
            PaymentStatus.Authorized => to is not PaymentStatus.Pending and not PaymentStatus.RequiresAction,
            _ => Rank(to) > Rank(from),
        };
    }
}
