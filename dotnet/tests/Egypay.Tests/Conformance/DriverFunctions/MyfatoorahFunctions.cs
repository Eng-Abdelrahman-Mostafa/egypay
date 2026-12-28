using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The myfatoorah driver's signature and status_map functions for the vector runner.</summary>
public sealed class MyfatoorahFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.myfatoorah", new Dictionary<string, VectorFunction>
        {
            ["webhook_signature"] = input =>
            {
                var n = input["code"];
                long? code = Json.Kind(n) == JsonValueKind.Number && Json.IsIntegerText(Json.NumberSource(n)!) ? Json.ToLong(n) : null;
                if (code is not { } c)
                {
                    throw new InvalidOperationException("`input.code` must be an integer");
                }
                var data = input["data"];
                var output = new JsonObject { ["message"] = MyfatoorahGateway.WebhookSignatureString(c, data) };
                if (Json.AsString(input["key"]) is { } key)
                {
                    output["signature"] = MyfatoorahGateway.WebhookSignature(key, c, data);
                }
                return output;
            },
        });
        r.Funcs("status_map.myfatoorah", new Dictionary<string, VectorFunction>
        {
            ["invoice_inquiry"] = input =>
            {
                var payment = new PaymentRef
                {
                    Reference = Str(input, "reference"),
                    ProviderReference = OptStr(input, "provider_reference"),
                    TransactionId = null,
                    Amount = MoneyOf(input["amount"]),
                    SaveCardFor = null,
                };
                var inquiry = MyfatoorahGateway.InvoiceInquiry("myfatoorah", input["invoice"], payment);
                return new JsonObject { ["status"] = inquiry.Status.Wire(), ["raw"] = inquiry.RawStatus };
            },
        });
    }
}
