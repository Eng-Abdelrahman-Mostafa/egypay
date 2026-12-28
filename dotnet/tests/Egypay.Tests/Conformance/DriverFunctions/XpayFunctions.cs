using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The xpay driver's signature and status_map functions for the vector runner.</summary>
public sealed class XpayFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.xpay", new Dictionary<string, VectorFunction>
        {
            ["signature_header"] = input =>
            {
                var t = Str(input, "timestamp");
                if (!long.TryParse(t, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var timestamp))
                {
                    throw new InvalidOperationException("`timestamp` must be an integer");
                }
                return new JsonObject { ["header"] = XpayGateway.SignatureHeaderFor(Str(input, "secret"), timestamp, Bytes(input["body"])) };
            },
            ["signed_payload"] = input => new JsonObject
            {
                ["payload"] = Encoding.UTF8.GetString(XpayGateway.SignedPayload(Str(input, "timestamp"), Bytes(input["body"]))),
            },
            ["parse_signature_header"] = input =>
            {
                var parsed = XpayGateway.ParseSignatureHeader(Str(input, "header"));
                if (parsed is null)
                {
                    return new JsonObject { ["parsed"] = null };
                }
                return new JsonObject
                {
                    ["parsed"] = new JsonObject { ["timestamp"] = parsed.Timestamp, ["v1"] = Json.StringArray(parsed.Signatures) },
                };
            },
        });
        r.Funcs("status_map.xpay", new Dictionary<string, VectorFunction>
        {
            ["session_status"] = input => new JsonObject
            {
                ["status"] = XpayGateway.SessionStatus(Str(input, "status"), Str(input, "payment_status")).Wire(),
            },
        });
    }
}
