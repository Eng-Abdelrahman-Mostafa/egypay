using System.Text;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The paytabs driver's signature and status_map functions for the vector runner.</summary>
public sealed class PaytabsFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.paytabs", new Dictionary<string, VectorFunction>
        {
            ["return_string"] = input => Signed(PaytabsGateway.ReturnString(StringMap(input, "fields")), input, Digests.HmacSha256Hex),
            ["ipn"] = input => new JsonObject
            {
                ["signature"] = Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(Str(input, "key")), Bytes(input["body"])),
            },
        });
        r.Funcs("status_map.paytabs", new Dictionary<string, VectorFunction>
        {
            ["status_of"] = input => new JsonObject
            {
                ["status"] = PaytabsGateway.StatusOf(Str(input, "response_status"), Str(input, "tran_type")).Wire(),
            },
        });
    }
}
