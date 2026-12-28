using System.Numerics;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Fees;

/// <summary>
/// A fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor units,
/// clamped to a minimum and maximum, applying to the transactions its filters match. The builder
/// methods return a new rule.
/// </summary>
/// <example>
/// <code>
/// var schedule = new FeeSchedule()
///     .Gateway(FeeRule.PercentBps(275).PlusFixed(300).ForProvider("paymob").ForMethod("card"))
///     .Gateway(FeeRule.PercentBps(150).Min(250).Max(1500).ForProvider("fawry"))
///     .Commission(FeeRule.PercentBps(500));
/// var b = schedule.Quote("paymob", Money.Egp(100_000), "card", false);
/// // b.GatewayCost.Minor == 3050, b.Commission.Minor == 5000, b.Net.Minor == 91950
/// </code>
/// </example>
public sealed record FeeRule
{
    /// <summary>The percentage in basis points (275 = 2.75%).</summary>
    public uint Bps { get; init; }

    /// <summary>The fixed part in minor units of the transaction's currency.</summary>
    public long FixedMinor { get; init; }

    /// <summary>The minimum fee in minor units.</summary>
    public long? MinMinor { get; init; }

    /// <summary>The maximum fee in minor units.</summary>
    public long? MaxMinor { get; init; }

    /// <summary>Restricts the rule to this provider (driver config name).</summary>
    public string? Provider { get; init; }

    /// <summary>Restricts the rule to this currency (ISO code).</summary>
    public string? Currency { get; init; }

    /// <summary>Restricts the rule to this method kind (card, wallet, kiosk, …).</summary>
    public string? Method { get; init; }

    /// <summary>A name for reports ("card processing", "platform commission").</summary>
    public string? Name { get; init; }

    /// <summary>A percentage fee in basis points.</summary>
    public static FeeRule PercentBps(uint bps) => new() { Bps = bps };

    /// <summary>A fixed fee in minor units.</summary>
    public static FeeRule Fixed(long minor) => new() { FixedMinor = minor };

    /// <summary>Set the fixed part.</summary>
    public FeeRule PlusFixed(long minor) => this with { FixedMinor = minor };

    /// <summary>Clamp the fee to at least minor.</summary>
    public FeeRule Min(long minor) => this with { MinMinor = minor };

    /// <summary>Clamp the fee to at most minor.</summary>
    public FeeRule Max(long minor) => this with { MaxMinor = minor };

    /// <summary>Restrict the rule to provider.</summary>
    public FeeRule ForProvider(string provider) => this with { Provider = provider };

    /// <summary>Restrict the rule to currency (upper-cased).</summary>
    public FeeRule ForCurrency(string currency) => this with { Currency = AsciiUpper(currency) };

    /// <summary>Restrict the rule to a method kind.</summary>
    public FeeRule ForMethod(string method) => this with { Method = method };

    /// <summary>Name the rule.</summary>
    public FeeRule Named(string name) => this with { Name = name };

    /// <summary>Whether the rule applies to provider, currency and method ("" = no method).</summary>
    public bool Matches(string provider, string currency, string method) =>
        (Provider is null || Provider == provider)
        && (Currency is null || AsciiEqualFold(Currency, currency))
        && (Method is null || (method.Length > 0 && Method == method));

    /// <summary>How specific the rule is (more filters win).</summary>
    public int Specificity => (Provider is null ? 0 : 1) + (Currency is null ? 0 : 1) + (Method is null ? 0 : 1);

    /// <summary>Percent (rounded half up) + fixed, clamped to min and max, on max(amount, 0).</summary>
    private (BigInteger Fee, BigInteger Gross) Raw(Money amount)
    {
        BigInteger gross = amount.Minor > 0 ? amount.Minor : 0;
        var fee = (gross * Bps + 5_000) / 10_000 + FixedMinor;
        if (MinMinor is { } min && fee < min)
        {
            fee = min;
        }
        if (MaxMinor is { } max && fee > max)
        {
            fee = max;
        }
        return (fee, gross);
    }

    /// <summary>The unclamped fee (surcharges).</summary>
    internal BigInteger RawFee(Money amount) => Raw(amount).Fee;

    /// <summary>The fee on amount, rounded half up to the minor unit, never more than the amount.</summary>
    public Money Fee(Money amount)
    {
        var (fee, gross) = Raw(amount);
        if (fee.Sign < 0)
        {
            fee = 0;
        }
        if (fee > gross)
        {
            fee = gross;
        }
        return new Money(FeeSchedule.Saturate(fee), amount.Currency);
    }

    /// <summary>The rule's JSON form (numbers as strings).</summary>
    public JsonObject ToJson() => new()
    {
        ["bps"] = Bps.ToString(System.Globalization.CultureInfo.InvariantCulture),
        ["fixed_minor"] = FixedMinor.ToString(System.Globalization.CultureInfo.InvariantCulture),
        ["min_minor"] = MinMinor?.ToString(System.Globalization.CultureInfo.InvariantCulture),
        ["max_minor"] = MaxMinor?.ToString(System.Globalization.CultureInfo.InvariantCulture),
        ["provider"] = Provider,
        ["currency"] = Currency,
        ["method"] = Method,
        ["name"] = Name,
    };

    internal static string AsciiUpper(string s) => string.Create(s.Length, s, (span, src) =>
    {
        for (var i = 0; i < src.Length; i++)
        {
            var c = src[i];
            span[i] = c is >= 'a' and <= 'z' ? (char)(c - 32) : c;
        }
    });

    internal static bool AsciiEqualFold(string a, string b)
    {
        if (a.Length != b.Length)
        {
            return false;
        }
        for (var i = 0; i < a.Length; i++)
        {
            var x = a[i] is >= 'A' and <= 'Z' ? (char)(a[i] + 32) : a[i];
            var y = b[i] is >= 'A' and <= 'Z' ? (char)(b[i] + 32) : b[i];
            if (x != y)
            {
                return false;
            }
        }
        return true;
    }
}

/// <summary>The fees on one transaction.</summary>
public sealed record FeeBreakdown
{
    /// <summary>What the customer paid.</summary>
    public required Money Gross { get; init; }

    /// <summary>What the gateway keeps.</summary>
    public required Money GatewayCost { get; init; }

    /// <summary>The platform's commission.</summary>
    public required Money Commission { get; init; }

    /// <summary>What is left: gross − gateway cost − commission (never below zero).</summary>
    public required Money Net { get; init; }

    /// <summary>The names of the rules that applied (gateway cost first).</summary>
    public IReadOnlyList<string> Rules { get; init; } = [];

    /// <summary>The vector/JSON form (minor units as strings).</summary>
    public JsonObject ToJson() => new()
    {
        ["gross"] = Gross.ToJson(),
        ["gateway_cost"] = GatewayCost.ToJson(),
        ["commission"] = Commission.ToJson(),
        ["net"] = Net.ToJson(),
        ["rules"] = Json.StringArray(Rules),
    };
}

/// <summary>The totals for one currency.</summary>
public sealed record FeeTotals
{
    /// <summary>The number of transactions counted.</summary>
    public long Count { get; init; }

    public required Money Gross { get; init; }

    public required Money GatewayCost { get; init; }

    public required Money Commission { get; init; }

    public required Money Net { get; init; }
}

/// <summary>
/// Gateway-cost, commission and surcharge rules. For each, the most specific matching rule
/// applies (ties: the first added).
/// </summary>
public sealed class FeeSchedule
{
    /// <summary>The gateway cost rules.</summary>
    public List<FeeRule> GatewayRules { get; } = [];

    /// <summary>The commission rules.</summary>
    public List<FeeRule> CommissionRules { get; } = [];

    /// <summary>The customer surcharge rules: added to what the customer pays for a gateway or method.</summary>
    public List<FeeRule> SurchargeRules { get; } = [];

    internal static long Saturate(BigInteger v) => v > long.MaxValue ? long.MaxValue : (long)v;

    private static FeeRule? Best(List<FeeRule> rules, string provider, string currency, string method)
    {
        FeeRule? o = null;
        foreach (var rule in rules)
        {
            if (!rule.Matches(provider, currency, method))
            {
                continue;
            }
            if (o is null || rule.Specificity > o.Specificity)
            {
                o = rule;
            }
        }
        return o;
    }

    /// <summary>Add a gateway-cost rule.</summary>
    public FeeSchedule Gateway(FeeRule rule)
    {
        GatewayRules.Add(rule);
        return this;
    }

    /// <summary>Add a commission rule.</summary>
    public FeeSchedule Commission(FeeRule rule)
    {
        CommissionRules.Add(rule);
        return this;
    }

    /// <summary>Add a customer surcharge rule.</summary>
    public FeeSchedule Surcharge(FeeRule rule)
    {
        SurchargeRules.Add(rule);
        return this;
    }

    /// <summary>
    /// The surcharge for paying amount through provider with method ("" = none); zero when no rule
    /// matches. A surcharge isn't capped by the amount: it is added to it.
    /// </summary>
    public Money SurchargeFor(string provider, Money amount, string method)
    {
        var rule = Best(SurchargeRules, provider, amount.Currency, method);
        if (rule is null)
        {
            return new Money(0, amount.Currency);
        }
        var fee = rule.RawFee(amount);
        return new Money(Saturate(fee.Sign < 0 ? 0 : fee), amount.Currency);
    }

    /// <summary>
    /// The fees on amount paid through provider with method ("" = none). A transaction paid from
    /// the customer's balance (no gateway involved) is free of both.
    /// </summary>
    public FeeBreakdown Quote(string provider, Money amount, string method, bool paidFromBalance)
    {
        var zero = new Money(0, amount.Currency);
        var rules = new List<string>();
        var gatewayCost = zero;
        var commission = zero;
        if (!paidFromBalance)
        {
            var gatewayRule = Best(GatewayRules, provider, amount.Currency, method);
            var commissionRule = Best(CommissionRules, provider, amount.Currency, method);
            foreach (var rule in new[] { gatewayRule, commissionRule })
            {
                if (rule?.Name is { } name)
                {
                    rules.Add(name);
                }
            }
            if (gatewayRule is not null)
            {
                gatewayCost = gatewayRule.Fee(amount);
            }
            if (commissionRule is not null)
            {
                commission = commissionRule.Fee(amount);
            }
        }
        var net = (BigInteger)amount.Minor - gatewayCost.Minor - commission.Minor;
        return new FeeBreakdown
        {
            Gross = amount,
            GatewayCost = gatewayCost,
            Commission = commission,
            Net = new Money(net.Sign > 0 ? (long)net : 0, amount.Currency),
            Rules = rules,
        };
    }

    /// <summary>Total breakdowns per currency code (codes sorted).</summary>
    public static SortedDictionary<string, FeeTotals> Summarize(IEnumerable<FeeBreakdown> breakdowns)
    {
        var totals = new SortedDictionary<string, FeeTotals>(StringComparer.Ordinal);
        foreach (var b in breakdowns)
        {
            var code = b.Gross.Currency;
            if (!totals.TryGetValue(code, out var entry))
            {
                var zero = new Money(0, code);
                entry = new FeeTotals { Gross = zero, GatewayCost = zero, Commission = zero, Net = zero };
            }
            totals[code] = entry with
            {
                Count = entry.Count + 1,
                Gross = new Money(entry.Gross.Minor + b.Gross.Minor, code),
                GatewayCost = new Money(entry.GatewayCost.Minor + b.GatewayCost.Minor, code),
                Commission = new Money(entry.Commission.Minor + b.Commission.Minor, code),
                Net = new Money(entry.Net.Minor + b.Net.Minor, code),
            };
        }
        return totals;
    }

    /// <summary>The schedule's JSON form.</summary>
    public JsonObject ToJson() => new()
    {
        ["gateway"] = Json.Array(GatewayRules.Select(r => (JsonNode?)r.ToJson())),
        ["commission"] = Json.Array(CommissionRules.Select(r => (JsonNode?)r.ToJson())),
        ["surcharge"] = Json.Array(SurchargeRules.Select(r => (JsonNode?)r.ToJson())),
    };
}
