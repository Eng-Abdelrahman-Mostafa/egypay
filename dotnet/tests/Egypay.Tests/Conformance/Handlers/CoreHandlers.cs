using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>The pure core operations: money, statuses, errors, scopes, secrets, config words, primitives.</summary>
public sealed class CoreHandlers : IHandlerSet
{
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
            "provider" => Errors.Provider(driver, OptStr(v, "status") is { } s ? int.Parse(s, CultureInfo.InvariantCulture) : 0, "", "refused"),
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

    public void Register(HandlerRegistry r)
    {
        r.Add("money.currency", c =>
        {
            string code;
            try
            {
                code = Currencies.Parse(Str(c.Input, "code"));
            }
            catch (EgypayException e)
            {
                return ErrorJson(e);
            }
            var n = Currencies.Numeric(code);
            return new JsonObject
            {
                ["code"] = code,
                ["exponent"] = Currencies.Exponent(code).ToString(CultureInfo.InvariantCulture),
                ["numeric"] = n is null ? null : n.Value.ToString(CultureInfo.InvariantCulture).PadLeft(3, '0'),
            };
        });
        r.Add("money.from_decimal", c =>
        {
            var currency = Currencies.Parse(Str(c.Input, "currency"));
            try
            {
                return new JsonObject { ["result"] = Currencies.FromDecimal(Str(c.Input, "amount"), currency).ToJson() };
            }
            catch (EgypayException e)
            {
                return ErrorJson(e);
            }
        });
        r.Add("money.to_decimal", c => new JsonObject { ["decimal"] = MoneyOf(c.Input["money"]).Decimal });
        r.Add("status.transition", c => new JsonObject
        {
            ["allowed"] = Statuses.Parse(Str(c.Input, "from")).CanTransitionTo(Statuses.Parse(Str(c.Input, "to"))),
        });
        r.Add("status.flags", c =>
        {
            var s = Statuses.Parse(Str(c.Input, "status"));
            return new JsonObject { ["is_paid"] = s.IsPaid(), ["is_open"] = s.IsOpen(), ["is_unsuccessful"] = s.IsUnsuccessful() };
        });
        r.Add("error.classify", c =>
        {
            var e = TestError(Obj(c.Input, "error"));
            return new JsonObject
            {
                ["allows_failover"] = e.AllowsFailover,
                ["is_ambiguous"] = e.IsAmbiguous,
                ["is_outage"] = e.IsOutage,
                ["is_signature_failure"] = e.IsSignatureFailure,
                ["webhook_status"] = e.WebhookStatus.ToString(CultureInfo.InvariantCulture),
            };
        });
        r.Add("scope.parse", c =>
        {
            Scope s;
            try
            {
                s = Scope.Parse(Str(c.Input, "value"));
            }
            catch (EgypayException e)
            {
                return ErrorJson(e);
            }
            var owner = s.TenantId ?? (s.IsCentral ? "" : null);
            return new JsonObject { ["scope"] = s.ToString(), ["owner_key"] = owner };
        });
        r.Add("secret.redact", c =>
        {
            var secrets = (c.Input["secrets"] as JsonArray ?? []).Select(n => Json.ValueText(n)).ToList();
            var text = Json.AsString(c.Input["text"]) is { } t ? Redact.Text(t, secrets) : null;
            return new JsonObject { ["value"] = Redact.Value(c.Input["value"], secrets), ["text"] = text };
        });
        r.Add("secret.is_sensitive_key", c => new JsonObject { ["sensitive"] = Redact.IsSensitiveKey(Str(c.Input, "key")) });
        r.Add("config.env_name", c => new JsonObject { ["env"] = ConfigWords.EnvName(Str(c.Input, "name")) });
        r.Add("config.parse", c =>
        {
            var value = Str(c.Input, "value");
            string? parsed = Str(c.Input, "kind") switch
            {
                "mode" => ConfigWords.TryParseMode(value)?.Wire(),
                "amount_policy" => ConfigWords.ParseAmountPolicy(value)?.Wire(),
                "storage" => ConfigWords.ParseStorage(value)?.Wire(),
                _ => throw new InvalidOperationException("unknown kind"),
            };
            return new JsonObject { ["parsed"] = parsed };
        });
        r.Add("signature.primitives", c =>
        {
            var i = c.Input;
            byte[] Key() => Bytes(i["key"]);
            byte[] Msg() => Bytes(i["message"]);
            return Str(i, "function") switch
            {
                "hmac_sha256_hex" => new JsonObject { ["output"] = Digests.HmacSha256Hex(Key(), Msg()) },
                "hmac_sha256_base64" => new JsonObject { ["output"] = Convert.ToBase64String(Digests.HmacSha256(Key(), Msg())) },
                "hmac_sha512_hex" => new JsonObject { ["output"] = Digests.HmacSha512Hex(Key(), Msg()) },
                "hmac_sha3_512_hex" => new JsonObject { ["output"] = Digests.Hex(Digests.HmacSha3512(Key(), Msg())) },
                "sha256_hex" => new JsonObject { ["output"] = Digests.Sha256Hex(Msg()) },
                "hex_eq" => new JsonObject { ["equal"] = Digests.HexEq(Str(i, "left"), Str(i, "right")) },
                "exact_eq" => new JsonObject { ["equal"] = Digests.ExactEq(Str(i, "left"), Str(i, "right")) },
                "constant_time_eq" => new JsonObject { ["equal"] = Digests.ConstantTimeEq(Bytes(i["left"]), Bytes(i["right"])) },
                "rfc3986" => new JsonObject { ["output"] = Digests.Rfc3986(Str(i, "text")) },
                "php_urlencode" => new JsonObject { ["output"] = Digests.PhpUrlEncode(Str(i, "text")) },
                var f => throw new InvalidOperationException("unknown primitive " + f),
            };
        });
    }
}
