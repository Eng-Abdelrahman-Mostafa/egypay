using System.Numerics;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Fx;

/// <summary>How the one rounding of a conversion rounds.</summary>
public enum Rounding
{
    /// <summary>To the nearest; ties away from zero (the default; PHP's round()).</summary>
    HalfUp,

    /// <summary>To the nearest; ties toward zero.</summary>
    HalfDown,

    /// <summary>To the nearest; ties to the even neighbour (banker's rounding).</summary>
    HalfEven,

    /// <summary>Away from zero.</summary>
    Up,

    /// <summary>Toward zero.</summary>
    Down,

    /// <summary>Toward positive infinity.</summary>
    Ceiling,

    /// <summary>Toward negative infinity.</summary>
    Floor,

    /// <summary>No rounding allowed: an inexact result is an error (rounding_necessary).</summary>
    Unnecessary,
}

/// <summary>Wire names of <see cref="Rounding"/>.</summary>
public static class Roundings
{
    private static readonly (Rounding Mode, string Wire)[] Names =
    [
        (Rounding.HalfUp, "half_up"), (Rounding.HalfDown, "half_down"), (Rounding.HalfEven, "half_even"),
        (Rounding.Up, "up"), (Rounding.Down, "down"), (Rounding.Ceiling, "ceiling"), (Rounding.Floor, "floor"),
        (Rounding.Unnecessary, "unnecessary"),
    ];

    /// <summary>The wire name (<c>half_up</c>).</summary>
    public static string Wire(this Rounding mode)
    {
        foreach (var (m, w) in Names)
        {
            if (m == mode)
            {
                return w;
            }
        }
        return "half_up";
    }

    /// <summary>The mode of an exact wire name, or null.</summary>
    public static Rounding? FromWire(string? text)
    {
        foreach (var (m, w) in Names)
        {
            if (w == text)
            {
                return m;
            }
        }
        return null;
    }

    /// <summary>Whether text is a rounding mode's exact wire name.</summary>
    public static bool IsRounding(string? text) => FromWire(text) is not null;

    /// <summary>Parse a wire name (surrounding white space ignored); an unknown name is a config error.</summary>
    public static Rounding Parse(string text)
    {
        var t = FxMath.TrimSpace(text);
        return FromWire(t) ?? throw Errors.Config($"unknown rounding mode `{t}`");
    }

    /// <summary>A rounding mode from a JSON value: the exact wire names only.</summary>
    public static Rounding FromJson(JsonNode? value) =>
        FromWire(Json.AsString(value)) ?? throw Errors.Config($"unknown rounding mode `{Json.ValueText(value)}`");
}

/// <summary>The FX error codes, shared with the other ports and the conformance vectors.</summary>
public static class FxCode
{
    /// <summary>A positive amount converted to less than one minor unit.</summary>
    public const string AmountTooSmall = "amount_too_small";

    /// <summary>Unnecessary rounding and the result is inexact.</summary>
    public const string RoundingNecessary = "rounding_necessary";

    /// <summary>A rate or per that isn't a positive decimal.</summary>
    public const string InvalidRate = "invalid_rate";

    /// <summary>The rate's currencies don't match the conversion.</summary>
    public const string CurrencyMismatch = "currency_mismatch";

    /// <summary>The refund would exceed the base total.</summary>
    public const string RefundExceedsPaid = "refund_exceeds_paid";

    /// <summary>No rate for the pair.</summary>
    public const string RateNotFound = "rate_not_found";

    /// <summary>The numbers are too large to convert exactly.</summary>
    public const string Overflow = "overflow";
}

/// <summary>Why a conversion or a refund share could not be computed.</summary>
public sealed class FxException : Exception
{
    public FxException(string code)
        : base(code)
    {
        Code = code;
    }

    public FxException()
        : this(FxCode.Overflow)
    {
    }

    public FxException(string message, Exception innerException)
        : base(message, innerException)
    {
        Code = message;
    }

    /// <summary>The FX code (<see cref="FxCode"/>).</summary>
    public string Code { get; }

    /// <summary>The error as egypay's fx error (code fx with this FX code).</summary>
    public EgypayException ToGatewayError() => Errors.Fx(Code);
}

/// <summary>
/// An exchange rate: <see cref="Rate"/> / <see cref="Per"/> units of <see cref="To"/> per unit of
/// <see cref="From"/>, as exact decimal strings (1 USD = 48.25 EGP is EGP → USD rate "1", per "48.25").
/// </summary>
public sealed record ExchangeRate
{
    /// <summary>The currency converted from.</summary>
    public string From { get; init; } = "";

    /// <summary>The currency converted to.</summary>
    public string To { get; init; } = "";

    /// <summary>The units of <see cref="To"/>…</summary>
    public string Rate { get; init; } = "";

    /// <summary>…per this many units of <see cref="From"/>.</summary>
    public string Per { get; init; } = "";

    /// <summary>The day the rate applies to (YYYY-MM-DD), when the source says.</summary>
    public string? On { get; init; }

    /// <summary>Where it came from (static, a provider name).</summary>
    public string Provider { get; init; } = "";

    /// <summary>rate units of <paramref name="to"/> per <paramref name="per"/> units of <paramref name="from"/> (provider "static"); invalid_rate when either isn't a positive decimal.</summary>
    public static ExchangeRate Create(string from, string to, string rate, string per)
    {
        var r = new ExchangeRate { From = from, To = to, Rate = rate, Per = per, Provider = "static" };
        FxMath.Ratio(r);
        return r;
    }

    /// <summary>The identity rate of a currency.</summary>
    public static ExchangeRate Identity(string currency) =>
        new() { From = currency, To = currency, Rate = "1", Per = "1", Provider = "identity" };

    /// <summary>The same rate the other way round (exact: rate and per swap).</summary>
    public ExchangeRate Inverse() => new() { From = To, To = From, Rate = Per, Per = Rate, On = On, Provider = Provider };

    /// <summary>The rate with a provider name.</summary>
    public ExchangeRate WithProvider(string provider) => this with { Provider = provider };

    /// <summary>The rate with the day it applies to.</summary>
    public ExchangeRate WithDay(string day) => this with { On = day };

    /// <summary>The JSON form (<c>on</c> omitted when unknown).</summary>
    public JsonObject ToJson()
    {
        var o = new JsonObject { ["from"] = From, ["to"] = To, ["rate"] = Rate, ["per"] = Per };
        if (On is not null)
        {
            o["on"] = On;
        }
        o["provider"] = Provider;
        return o;
    }

    /// <summary>A rate from its JSON form (<c>on</c> and <c>provider</c> optional); currencies are validated.</summary>
    public static ExchangeRate FromJson(JsonNode? value)
    {
        var v = value as JsonObject ?? [];
        string S(string k) => Json.AsString(v[k]) ?? "";
        return new ExchangeRate
        {
            From = Json.AsString(v["from"]) is { } f ? Currencies.Parse(f) : "",
            To = Json.AsString(v["to"]) is { } t ? Currencies.Parse(t) : "",
            Rate = S("rate"),
            Per = S("per"),
            On = Json.AsString(v["on"]),
            Provider = S("provider"),
        };
    }
}

/// <summary>A reduced fraction.</summary>
internal readonly record struct Frac(BigInteger N, BigInteger D);

/// <summary>
/// The exact arithmetic. It mirrors the reference's 128-bit checked integers: any intermediate
/// value outside that range is an overflow.
/// </summary>
internal static class FxMath
{
    private static readonly BigInteger MaxI128 = (BigInteger.One << 127) - 1;
    private static readonly BigInteger MinI128 = -(BigInteger.One << 127);

    /// <summary>Go's strings.TrimSpace.</summary>
    public static string TrimSpace(string s)
    {
        static bool Ws(char c) => c is '\t' or '\n' or '\v' or '\f' or '\r' or ' ' or '\u0085' or '\u00a0' or '\u1680'
            or (>= '\u2000' and <= '\u200a') or '\u2028' or '\u2029' or '\u202f' or '\u205f' or '\u3000';
        var start = 0;
        var end = s.Length;
        while (start < end && Ws(s[start]))
        {
            start++;
        }
        while (end > start && Ws(s[end - 1]))
        {
            end--;
        }
        return s[start..end];
    }

    public static bool InI128(BigInteger v) => v <= MaxI128 && v >= MinI128;

    public static BigInteger CheckedMul(BigInteger a, BigInteger b)
    {
        var o = a * b;
        return InI128(o) ? o : throw new FxException(FxCode.Overflow);
    }

    public static BigInteger Pow10(int exponent) =>
        exponent > 38 ? throw new FxException(FxCode.Overflow) : BigInteger.Pow(10, exponent);

    /// <summary>-?digits[.digits] (either side may be empty, not both).</summary>
    public static (BigInteger Mantissa, int Scale)? ParseDecimal(string input)
    {
        var text = TrimSpace(input);
        var negative = false;
        if (text.StartsWith('-'))
        {
            negative = true;
            text = text[1..];
        }
        var dot = text.IndexOf('.', StringComparison.Ordinal);
        var whole = dot == -1 ? text : text[..dot];
        var fraction = dot == -1 ? "" : text[(dot + 1)..];
        if (whole.Length == 0 && fraction.Length == 0)
        {
            return null;
        }
        var mantissa = BigInteger.Zero;
        foreach (var c in whole + fraction)
        {
            if (c is < '0' or > '9')
            {
                return null;
            }
            mantissa = mantissa * 10 + (c - '0');
            if (!InI128(mantissa))
            {
                return null;
            }
        }
        return (negative ? -mantissa : mantissa, fraction.Length);
    }

    private static BigInteger Gcd(BigInteger a, BigInteger b)
    {
        var g = BigInteger.GreatestCommonDivisor(a, b);
        return g.IsZero ? BigInteger.One : g;
    }

    public static Frac Reduce(BigInteger n, BigInteger d)
    {
        var g = Gcd(n, d);
        var rn = n / g;
        var rd = d / g;
        if (rd.Sign < 0)
        {
            rn = -rn;
            rd = -rd;
        }
        return new Frac(rn, rd);
    }

    /// <summary>Multiply two reduced fractions, reducing crosswise first to stay in range.</summary>
    public static Frac Mul(Frac a, Frac b)
    {
        var g1 = Gcd(a.N, b.D);
        var g2 = Gcd(b.N, a.D);
        var n = CheckedMul(a.N / g1, b.N / g2);
        var d = CheckedMul(a.D / g2, b.D / g1);
        return Reduce(n, d);
    }

    /// <summary>Round numerator / denominator (denominator &gt; 0) to an integer.</summary>
    public static BigInteger Round(BigInteger numerator, BigInteger denominator, Rounding mode)
    {
        var quotient = BigInteger.DivRem(numerator, denominator, out var remainder);
        if (remainder.Sign < 0)
        {
            quotient -= 1;
            remainder += denominator;
        }
        if (remainder.IsZero)
        {
            return quotient;
        }
        var negative = numerator.Sign < 0;
        var ceiling = quotient + 1;
        var towardZero = negative ? ceiling : quotient;
        var away = negative ? quotient : ceiling;
        var twice = remainder * 2;
        var half = twice < denominator ? -1 : twice > denominator ? 1 : 0;
        switch (mode)
        {
            case Rounding.Floor:
                return quotient;
            case Rounding.Ceiling:
                return ceiling;
            case Rounding.Down:
                return towardZero;
            case Rounding.Up:
                return away;
            case Rounding.Unnecessary:
                throw new FxException(FxCode.RoundingNecessary);
        }
        if (half < 0)
        {
            return quotient;
        }
        if (half > 0)
        {
            return ceiling;
        }
        return mode switch
        {
            Rounding.HalfUp => away,
            Rounding.HalfDown => towardZero,
            _ => quotient.IsEven ? quotient : ceiling,
        };
    }

    /// <summary>rate / per, reduced; invalid_rate when either isn't a positive decimal.</summary>
    public static Frac Ratio(ExchangeRate r)
    {
        var rate = ParseDecimal(r.Rate);
        var per = ParseDecimal(r.Per);
        if (rate is null || per is null || rate.Value.Mantissa.Sign <= 0 || per.Value.Mantissa.Sign <= 0)
        {
            throw new FxException(FxCode.InvalidRate);
        }
        var ps = Pow10(per.Value.Scale);
        var rs = Pow10(rate.Value.Scale);
        return Reduce(CheckedMul(rate.Value.Mantissa, ps), CheckedMul(per.Value.Mantissa, rs));
    }

    public static long ToInt64(BigInteger v) =>
        v > long.MaxValue || v < long.MinValue ? throw new FxException(FxCode.Overflow) : (long)v;
}

/// <summary>
/// Converts amounts between currencies: exact rates, one rounding, locked quotes and refund shares.
/// </summary>
/// <remarks>
/// <code>
/// exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
/// result = round(exact / step, rounding) × step
/// </code>
/// The result must be at least one minor unit: a positive amount that converts to nothing is an
/// error (amount_too_small), never a free payment.
/// </remarks>
public static class Conversion
{
    /// <summary>
    /// Convert <paramref name="amount"/> with <paramref name="rate"/> into <c>rate.To</c>, rounding once to a
    /// multiple of <paramref name="step"/> (at least 1), with a markup in basis points applied before the rounding.
    /// Throws <see cref="FxException"/>: currency_mismatch, invalid_rate, rounding_necessary,
    /// amount_too_small, overflow.
    /// </summary>
    public static Money Convert(Money amount, ExchangeRate rate, Rounding rounding, uint markupBps, long step)
    {
        if (rate.From != amount.Currency)
        {
            throw new FxException(FxCode.CurrencyMismatch);
        }
        var r = rate.From == rate.To && rate.Rate == rate.Per ? new Frac(1, 1) : FxMath.Ratio(rate);
        var shift = Currencies.Exponent(rate.To) - Currencies.Exponent(amount.Currency);
        var power = FxMath.Pow10(Math.Abs(shift));
        var scale = shift < 0 ? new Frac(1, power) : new Frac(power, 1);
        var markup = FxMath.Reduce(10_000 + (BigInteger)markupBps, 10_000);
        var s = step < 1 ? 1 : step;
        var exact = new Frac(amount.Minor, 1);
        foreach (var factor in new[] { r, scale, markup, new Frac(1, s) })
        {
            exact = FxMath.Mul(exact, factor);
        }
        var units = FxMath.Round(exact.N, exact.D, rounding);
        var minor = FxMath.CheckedMul(units, s);
        if (amount.Minor > 0 && minor < 1)
        {
            throw new FxException(FxCode.AmountTooSmall);
        }
        return new Money(FxMath.ToInt64(minor), rate.To);
    }

    /// <summary>
    /// Round an amount already in its currency to a multiple of step (half up). Used for
    /// surcharged totals in a currency whose gateway takes only multiples of a step.
    /// </summary>
    public static Money RoundToStep(Money amount, long step)
    {
        var s = step < 1 ? 1 : step;
        if (amount.Minor % s == 0)
        {
            return amount;
        }
        var minor = FxMath.Round(amount.Minor, s, Rounding.HalfUp) * s;
        return new Money(minor > long.MaxValue || minor < long.MinValue ? amount.Minor : (long)minor, amount.Currency);
    }

    /// <summary>
    /// The presentment share of a refund given in the base currency, rounded cumulatively so many
    /// small refunds never exceed the presentment total and the refund that completes the base
    /// total refunds exactly the remainder. Throws <see cref="FxException"/>: currency_mismatch,
    /// refund_exceeds_paid, overflow.
    /// </summary>
    public static Money RefundShare(Money baseTotal, Money presentmentTotal, Money baseRefund, Money baseRefundedBefore, Money presentmentRefundedBefore)
    {
        if (baseRefund.Currency != baseTotal.Currency || baseRefundedBefore.Currency != baseTotal.Currency
            || presentmentRefundedBefore.Currency != presentmentTotal.Currency)
        {
            throw new FxException(FxCode.CurrencyMismatch);
        }
        var after = (BigInteger)baseRefundedBefore.Minor + baseRefund.Minor;
        if (baseRefund.Minor <= 0 || after > baseTotal.Minor || baseTotal.Minor <= 0)
        {
            throw new FxException(FxCode.RefundExceedsPaid);
        }
        var product = FxMath.CheckedMul(after, presentmentTotal.Minor);
        var cumulative = FxMath.Round(product, baseTotal.Minor, Rounding.HalfUp);
        var share = cumulative - presentmentRefundedBefore.Minor;
        if (share.Sign < 0)
        {
            throw new FxException(FxCode.RefundExceedsPaid);
        }
        return new Money(FxMath.ToInt64(share), presentmentTotal.Currency);
    }
}

/// <summary>
/// Where exchange rates come from. <c>on</c> is the UTC day the quote is made (YYYY-MM-DD); a
/// source returns its latest rate on or before it. Null means it has no rate for the pair.
/// </summary>
public interface IRateSource
{
    ValueTask<ExchangeRate?> RateAsync(Ctx ctx, string from, string to, string on);
}

/// <summary>Rates set in code or configuration. A pair is found directly or inverted exactly.</summary>
public sealed class StaticRates : IRateSource
{
    private readonly List<ExchangeRate> _rates = [];
    private readonly Lock _lock = new();

    /// <summary>Add a rate.</summary>
    public StaticRates With(ExchangeRate rate)
    {
        lock (_lock)
        {
            _rates.Add(rate);
        }
        return this;
    }

    /// <summary>The rate for a pair, without I/O: the identity, the latest direct rate, else the latest reverse rate inverted.</summary>
    public ExchangeRate? Find(string from, string to)
    {
        if (from == to)
        {
            return ExchangeRate.Identity(from);
        }
        lock (_lock)
        {
            for (var i = _rates.Count - 1; i >= 0; i--)
            {
                var r = _rates[i];
                if (r.From == from && r.To == to)
                {
                    return r;
                }
            }
            for (var i = _rates.Count - 1; i >= 0; i--)
            {
                var r = _rates[i];
                if (r.From == to && r.To == from)
                {
                    return r.Inverse();
                }
            }
        }
        return null;
    }

    /// <summary>Every rate.</summary>
    public IReadOnlyList<ExchangeRate> Rates()
    {
        lock (_lock)
        {
            return [.. _rates];
        }
    }

    public ValueTask<ExchangeRate?> RateAsync(Ctx ctx, string from, string to, string on) => ValueTask.FromResult(Find(from, to));

    /// <summary>Parse EGYPAY_FX_RATES-style text: <c>EGP:USD=1/48.25,EGP:SAR=1/13.10</c> (from:to=rate/per, /per optional).</summary>
    public static StaticRates Parse(string text)
    {
        var rates = new StaticRates();
        foreach (var raw in text.Split(','))
        {
            var entry = FxMath.TrimSpace(raw);
            if (entry.Length == 0)
            {
                continue;
            }
            EgypayException Malformed() => Errors.Config($"malformed exchange rate `{entry}`");
            var eq = entry.IndexOf('=', StringComparison.Ordinal);
            if (eq < 0)
            {
                throw Malformed();
            }
            var pair = entry[..eq];
            var value = entry[(eq + 1)..];
            var colon = pair.IndexOf(':', StringComparison.Ordinal);
            if (colon < 0)
            {
                throw Malformed();
            }
            var slash = value.IndexOf('/', StringComparison.Ordinal);
            var rate = slash < 0 ? value : value[..slash];
            var per = slash < 0 ? "1" : value[(slash + 1)..];
            var from = Currencies.Parse(FxMath.TrimSpace(pair[..colon]));
            var to = Currencies.Parse(FxMath.TrimSpace(pair[(colon + 1)..]));
            try
            {
                rates.With(ExchangeRate.Create(from, to, FxMath.TrimSpace(rate), FxMath.TrimSpace(per)));
            }
            catch (FxException e)
            {
                throw e.ToGatewayError();
            }
        }
        return rates;
    }
}

/// <summary>The registered rate source (none by default: only currency "base" routes work then).</summary>
public sealed class Rates(IRateSource? source = null)
{
    public IRateSource? Source { get; } = source;

    /// <summary>Whether a source is registered.</summary>
    public bool IsAvailable => Source is not null;

    /// <summary>The rate for a pair (the identity without a source when the currencies are equal).</summary>
    public async ValueTask<ExchangeRate?> RateAsync(Ctx ctx, string from, string to, string on)
    {
        if (from == to)
        {
            return ExchangeRate.Identity(from);
        }
        if (Source is null)
        {
            return null;
        }
        return await Source.RateAsync(ctx, from, to, on);
    }
}

/// <summary>The FX settings: rounding, markup, quote lifetime.</summary>
public sealed record FxSettings
{
    /// <summary>The one rounding (EGYPAY_FX_ROUNDING, default half_up).</summary>
    public Rounding Rounding { get; init; } = Rounding.HalfUp;

    /// <summary>A spread in basis points added before the rounding (EGYPAY_FX_MARKUP_BPS, default 0).</summary>
    public uint MarkupBps { get; init; }

    /// <summary>How long a quote's rate is locked (EGYPAY_FX_QUOTE_TTL, default 1800).</summary>
    public long QuoteTtlSeconds { get; init; } = 30 * 60;

    /// <summary>half_up, no markup and a 30-minute quote lifetime.</summary>
    public static FxSettings Default => new();
}

/// <summary>A table of rates by (from, to), as used by an evaluation.</summary>
public sealed class RateTable
{
    private readonly Dictionary<(string, string), ExchangeRate> _rates = [];

    /// <summary>A table of rates; a later rate for the same pair replaces an earlier one.</summary>
    public RateTable(IEnumerable<ExchangeRate>? rates = null)
    {
        foreach (var r in rates ?? [])
        {
            Insert(r);
        }
    }

    /// <summary>Add a rate.</summary>
    public void Insert(ExchangeRate rate) => _rates[(rate.From, rate.To)] = rate;

    /// <summary>The rate for a pair: direct, inverted, or the identity.</summary>
    public ExchangeRate? Find(string from, string to)
    {
        if (from == to)
        {
            return ExchangeRate.Identity(from);
        }
        if (_rates.TryGetValue((from, to), out var direct))
        {
            return direct;
        }
        if (_rates.TryGetValue((to, from), out var reverse))
        {
            return reverse.Inverse();
        }
        return null;
    }

    /// <summary>Whether there are no rates.</summary>
    public bool IsEmpty => _rates.Count == 0;
}
