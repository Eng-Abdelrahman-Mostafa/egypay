using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The geidea driver's signature and status_map functions for the vector runner.</summary>
public sealed class GeideaFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.geidea", new Dictionary<string, VectorFunction>
        {
            ["session_signature"] = input => new JsonObject
            {
                ["signature"] = GeideaGateway.SessionSignature(
                    Str(input, "api_password"),
                    Str(input, "public_key"),
                    Str(input, "amount"),
                    Str(input, "currency"),
                    Str(input, "reference"),
                    Str(input, "timestamp")),
            },
            ["callback_string"] = input =>
                Signed(GeideaGateway.CallbackString(Str(input, "public_key"), input["order"], Str(input, "timestamp")), input, Digests.HmacSha256Base64),
        });
        r.Funcs("status_map.geidea", new Dictionary<string, VectorFunction>
        {
            ["status_of"] = input =>
            {
                var (status, raw) = GeideaGateway.StatusOf(input["order"]);
                return new JsonObject { ["status"] = status.Wire(), ["raw"] = raw };
            },
        });
    }
}
