using System.Text.Json.Nodes;
using Egypay.Drivers;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The paysky driver's signature functions for the vector runner.</summary>
public sealed class PayskyFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.paysky", new Dictionary<string, VectorFunction>
        {
            ["secure_hash"] = input => new JsonObject
            {
                ["signature"] = PayskyGateway.SecureHash(Str(input, "secret_hex"), StringMap(input, "fields")),
            },
        });
    }
}
