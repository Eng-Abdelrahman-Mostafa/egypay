using Egypay.Drivers;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The fawaterak driver's signature functions for the vector runner.</summary>
public sealed class FawaterakFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.fawaterak", new Dictionary<string, VectorFunction>
        {
            ["paid_hash_string"] = input => Signed(
                FawaterakGateway.PaidHashString(Str(input, "invoice_id"), Str(input, "invoice_key"), Str(input, "payment_method")),
                input,
                Digests.HmacSha256Hex),
            ["expiry_hash_string"] = input => Signed(
                FawaterakGateway.ExpiryHashString(Str(input, "reference_id"), Str(input, "payment_method")),
                input,
                Digests.HmacSha256Hex),
        });
    }
}
