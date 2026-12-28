using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The paymob driver's <c>signature.*</c> and <c>status_map.*</c> functions.</summary>
public sealed class PaymobFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.paymob", new Dictionary<string, VectorFunction>
        {
            ["transaction_hmac_string"] = input => Signed(Paymob.TransactionHmacString(input["obj"]), input, Digests.HmacSha512Hex),
            ["return_hmac_string"] = input => Signed(Paymob.ReturnHmacString(StringMap(input, "query")), input, Digests.HmacSha512Hex),
        });
        r.Funcs("status_map.paymob", new Dictionary<string, VectorFunction>
        {
            ["transaction_status"] = input =>
            {
                var (status, raw) = Paymob.TransactionStatus(input["obj"]);
                return new JsonObject { ["status"] = status.Wire(), ["raw"] = raw };
            },
        });
    }
}
