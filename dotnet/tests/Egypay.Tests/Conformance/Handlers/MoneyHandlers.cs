using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Circuit;
using Egypay.Fees;
using Egypay.Fx;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>The money operations: currency conversion, fees and the circuit breaker.</summary>
public sealed class MoneyHandlers : IHandlerSet
{
    private static JsonNode? FxResult(Func<Money> f)
    {
        try
        {
            return f().ToJson();
        }
        catch (FxException e)
        {
            return new JsonObject { ["error"] = e.Code };
        }
    }

    /// <summary>A decimal string as an unsigned 32-bit integer.</summary>
    private static uint U32(string text)
    {
        if (text.Length == 0 || !text.All(char.IsAsciiDigit) || !uint.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out var n))
        {
            throw new InvalidOperationException($"`{text}` is not an unsigned 32-bit integer");
        }
        return n;
    }

    /// <summary>A rule whose numbers are decimal strings.</summary>
    private static FeeRule FeeRuleOf(JsonNode? value)
    {
        var v = value as JsonObject ?? [];
        long? OptInt(string key) => Json.AsString(v[key]) is not null ? Int(v, key) : null;
        return new FeeRule
        {
            Bps = Json.AsString(v["bps"]) is { } bps ? U32(bps) : 0,
            FixedMinor = Json.AsString(v["fixed_minor"]) is not null ? Int(v, "fixed_minor") : 0,
            MinMinor = OptInt("min_minor"),
            MaxMinor = OptInt("max_minor"),
            Provider = Json.AsString(v["provider"]),
            Currency = Json.AsString(v["currency"]),
            Method = Json.AsString(v["method"]),
            Name = Json.AsString(v["name"]),
        };
    }

    private static IEnumerable<FeeRule> FeeRules(JsonNode? value) =>
        value is JsonArray a ? a.Select(FeeRuleOf).ToList() : [];

    /// <summary>An error of a code from the closed vocabulary (errors.md).</summary>
    private static EgypayException TestError(JsonObject v)
    {
        var driver = OptStr(v, "driver") ?? "x";
        bool Flag(string k) => Json.IsTrue(v[k]);
        return Str(v, "code") switch
        {
            "unknown_driver" => Errors.UnknownDriver(driver),
            "not_configured" => Errors.NotConfigured(driver, "key"),
            "invalid_request" => Errors.InvalidRequest("bad"),
            "unsupported" => Errors.Unsupported(driver, "refund"),
            "provider" => Errors.Provider(driver, OptStr(v, "status") is { } s ? int.Parse(s, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture) : 0, "", "refused"),
            "http" => Errors.Http(driver, "unreachable", Flag("timeout"), Flag("connected")),
            "circuit_open" => Errors.CircuitOpen(driver),
            "unavailable" => Errors.Unavailable(driver, "off"),
            "decode" => Errors.Decode(driver, "not JSON"),
            "missing_signature" => Errors.MissingSignature(driver),
            "invalid_signature" => Errors.InvalidSignature(driver),
            "stale_callback" => Errors.StaleCallback(driver),
            "not_found" => Errors.NotFound("pay_x"),
            "idempotency_conflict" => Errors.IdempotencyConflict("key"),
            "refund_exceeds_paid" => Errors.RefundExceedsPaid("2", "1"),
            "invalid_state" => Errors.InvalidState("pay_x", "paid", "voided"),
            "config" => Errors.Config("bad"),
            "fx" => Errors.Fx("no_rate"),
            "not_allowed" => Errors.NotAllowed(driver, ""),
            "no_gateway" => Errors.NoGateway(),
            "framework" => Errors.Framework("boom"),
            "database" => new EgypayException(ErrorCode.Database, "boom") { Retryable = Flag("retryable") },
            var code => throw new InvalidOperationException("unknown error code " + code),
        };
    }

    /// <summary>
    /// Drive a breaker step by step. cooldown is zero (the half-open state comes at once) or long
    /// (it never comes during the case); the clock is frozen.
    /// </summary>
    private static async Task<JsonNode?> CircuitSequence(Ctx ctx, VectorCase c)
    {
        var input = c.Input;
        var cooldown = Str(input, "cooldown") switch
        {
            "zero" => TimeSpan.Zero,
            "long" => TimeSpan.FromHours(1),
            var other => throw new InvalidOperationException($"unknown cooldown {other}"),
        };
        var frozen = ctx.WithTime(new DateTimeOffset(2026, 12, 18, 12, 0, 0, TimeSpan.Zero));
        var breaker = new Breaker(U32(Str(input, "threshold")), cooldown);
        var closed = new JsonArray();
        foreach (var raw in input["steps"] as JsonArray ?? [])
        {
            var step = raw as JsonObject ?? [];
            var owner = OptStr(step, "owner") ?? "";
            var name = Str(step, "gateway");
            switch (Str(step, "do"))
            {
                case "record":
                    await breaker.RecordAsync(frozen, owner, name, step["error"] is JsonObject e ? TestError(e) : null);
                    break;
                case "check":
                    closed.Add(await breaker.IsClosedAsync(frozen, owner, name));
                    break;
                case var other:
                    throw new InvalidOperationException($"unknown step {other}");
            }
        }
        return new JsonObject { ["closed"] = closed };
    }

    public void Register(HandlerRegistry r)
    {
        r.Add("fx.convert", c =>
        {
            var input = c.Input;
            var rate = ExchangeRate.FromJson(input["rate"]);
            var rounding = Roundings.Parse(Str(input, "rounding"));
            var markup = U32(Str(input, "markup_bps"));
            var step = Int(input, "step");
            return FxResult(() => Conversion.Convert(MoneyOf(input["base"]), rate, rounding, markup, step));
        });
        r.Add("fx.refund_share", c =>
        {
            Money M(string key) => MoneyOf(c.Input[key]);
            return FxResult(() => Conversion.RefundShare(M("base_total"), M("presentment_total"), M("base_refund"), M("base_refunded_before"), M("presentment_refunded_before")));
        });
        r.Add("fees.fee", c => new JsonObject { ["fee"] = FeeRuleOf(c.Input["rule"]).Fee(MoneyOf(c.Input["amount"])).ToJson() });
        r.Add("fees.quote", c =>
        {
            var input = c.Input;
            var schedule = new FeeSchedule();
            var raw = Obj(input, "schedule");
            foreach (var rule in FeeRules(raw["gateway"]))
            {
                schedule.Gateway(rule);
            }
            foreach (var rule in FeeRules(raw["commission"]))
            {
                schedule.Commission(rule);
            }
            foreach (var rule in FeeRules(raw["surcharge"]))
            {
                schedule.Surcharge(rule);
            }
            var amount = MoneyOf(input["amount"]);
            var method = OptStr(input, "method") ?? "";
            var provider = Str(input, "provider");
            var quote = schedule.Quote(provider, amount, method, Json.IsTrue(input["paid_from_balance"]));
            return new JsonObject { ["quote"] = quote.ToJson(), ["surcharge"] = schedule.SurchargeFor(provider, amount, method).ToJson() };
        });
        r.Add("circuit.sequence", CircuitSequence);
    }
}
