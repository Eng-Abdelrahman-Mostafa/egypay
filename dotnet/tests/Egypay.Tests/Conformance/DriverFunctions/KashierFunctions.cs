using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The kashier driver's <c>signature.*</c> and <c>status_map.*</c> functions.</summary>
public sealed class KashierFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.kashier", new Dictionary<string, VectorFunction>
        {
            ["order_hash"] = input => new JsonObject
            {
                ["signature"] = Kashier.OrderHash(
                    Str(input, "api_key"), Str(input, "merchant_id"), Str(input, "order"), Str(input, "amount"),
                    Str(input, "currency"), OptStr(input, "customer_reference")),
            },
            ["tokenization_hash"] = input => new JsonObject
            {
                ["signature"] = Kashier.TokenizationHash(Str(input, "api_key"), Str(input, "merchant_id"), Str(input, "customer_reference")),
            },
            ["webhook_signature_string"] = input => Signed(Kashier.WebhookSignatureString(input["data"]), input, Digests.HmacSha256Hex),
        });
        r.Funcs("status_map.kashier", new Dictionary<string, VectorFunction>
        {
            ["status_of"] = input => new JsonObject { ["status"] = Kashier.StatusOf(Str(input, "raw")).Wire() },
            ["operation_status"] = input => new JsonObject { ["operation_status"] = OperationResult.Wire(Kashier.OperationStatusOf(input["body"])) },
        });
    }
}
