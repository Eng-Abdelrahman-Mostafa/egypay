using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The fawry driver's <c>signature.*</c> and <c>status_map.*</c> functions.</summary>
public sealed class FawryFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        r.Funcs("signature.fawry", new Dictionary<string, VectorFunction>
        {
            ["notification_string"] = input => new JsonObject { ["message"] = FawryGateway.NotificationString(input["payload"]) },
            ["checkout_string"] = input =>
            {
                var items = (input["items"] as JsonArray ?? []).Select(raw =>
                {
                    var item = raw as JsonObject ?? [];
                    return new Item
                    {
                        Id = Str(item, "id"),
                        Name = Str(item, "name"),
                        Description = null,
                        UnitPrice = MoneyOf(item["unit_price"]),
                        Quantity = unchecked((uint)Int(item, "quantity")),
                    };
                }).ToList();
                return new JsonObject
                {
                    ["message"] = FawryGateway.CheckoutString(
                        Str(input, "merchant_code"), Str(input, "reference"), Str(input, "profile"), Str(input, "return_url"), items),
                };
            },
        });
        r.Funcs("status_map.fawry", new Dictionary<string, VectorFunction>
        {
            ["status_of"] = input => new JsonObject { ["status"] = FawryGateway.StatusOf(Str(input, "raw")).Wire() },
        });
    }
}
