using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The opay driver's signature and status_map functions for the vector runner.</summary>
public sealed class OpayFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.opay", new Dictionary<string, VectorFunction>
        {
            ["callback_string"] = input => Signed(OpayGateway.CallbackString(input["payload"]), input, Digests.HmacSha3512Hex),
            ["sorted"] = input => new JsonObject { ["json"] = OpayGateway.SortedJson(input["value"]) },
        });
        r.Funcs("status_map.opay", new Dictionary<string, VectorFunction>
        {
            ["status_of"] = input => new JsonObject { ["status"] = OpayGateway.StatusOf(Str(input, "raw")).Wire() },
        });
    }
}
