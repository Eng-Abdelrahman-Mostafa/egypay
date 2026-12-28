using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Store;

/// <summary>The JSON egypay stores in its columns (the shape every port reads and writes).</summary>
public static class StoredJson
{
    /// <summary>The JSON text of value (null for null).</summary>
    public static string? Text(JsonNode? value) => value is null ? null : Json.Encode(value);

    /// <summary>A stored JSON column decoded (null when empty or not JSON).</summary>
    public static JsonNode? Decode(object? value)
    {
        var text = Db.Row.ToText(value);
        if (string.IsNullOrEmpty(text))
        {
            return null;
        }
        return Json.TryDecode(text, out var node) ? node : null;
    }

    /// <summary>A stored column as JSON text (null when NULL).</summary>
    public static string? RawText(object? value) => Db.Row.ToText(value);

    /// <summary>The stored JSON of a webhook event (every field, its raw payload included).</summary>
    public static string WebhookEventText(WebhookEvent e) => Json.Encode(new JsonObject
    {
        ["provider"] = e.Provider,
        ["kind"] = e.Kind,
        ["reference"] = e.Reference,
        ["provider_reference"] = e.ProviderReference,
        ["transaction_id"] = e.TransactionId,
        ["status"] = e.Status.Wire(),
        ["raw_status"] = e.RawStatus,
        ["amount"] = e.Amount?.ToJsonNumber(),
        ["method"] = e.Method?.ToJson(),
        ["event_key"] = e.EventKey,
        ["signed_at"] = e.SignedAt,
        ["card"] = e.Card?.ToJson(),
        ["completion"] = e.Completion,
        ["payer_country"] = e.PayerCountry,
        ["dispute"] = e.Dispute?.ToJson(),
        ["raw"] = e.Raw?.DeepClone(),
    });

    private static string? Str(JsonNode? node) => Json.Kind(node) == JsonValueKind.String ? Json.AsString(node) : null;

    private static int? Int(JsonNode? node) => Json.Kind(node) == JsonValueKind.Number && Json.ToLong(node) is { } n ? (int)n : null;

    /// <summary>A webhook event from its stored JSON.</summary>
    public static WebhookEvent WebhookEventFrom(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw Errors.Framework("stored webhook event: not an object");
        }
        try
        {
            CardToken? card = o["card"] is JsonObject c
                ? new CardToken
                {
                    Token = Str(c["token"]) ?? "",
                    LastFour = Str(c["last_four"]),
                    Brand = Str(c["brand"]),
                    ExpiryMonth = Int(c["expiry_month"]),
                    ExpiryYear = Int(c["expiry_year"]),
                    ProviderCustomer = Str(c["provider_customer"]),
                    Kind = Str(c["kind"]) ?? "card",
                }
                : null;
            Dispute? dispute = o["dispute"] is JsonObject d ? new Dispute(Str(d["id"]) ?? "", Str(d["state"]) ?? "", Str(d["reason"])) : null;
            return new WebhookEvent
            {
                Provider = Str(o["provider"]) ?? "",
                Kind = Str(o["kind"]) ?? WebhookKind.Payment,
                Reference = Str(o["reference"]),
                ProviderReference = Str(o["provider_reference"]),
                TransactionId = Str(o["transaction_id"]),
                Status = Statuses.Parse(Str(o["status"]) ?? ""),
                RawStatus = Str(o["raw_status"]) ?? "",
                Amount = o["amount"] is null ? null : Money.FromJson(o["amount"]),
                Method = o["method"] is null ? null : PaymentMethod.Parse(o["method"]),
                EventKey = Str(o["event_key"]) ?? "",
                SignedAt = o["signed_at"] is null ? null : Json.ToLong(o["signed_at"]),
                Card = card,
                Completion = Str(o["completion"]),
                PayerCountry = Str(o["payer_country"]),
                Dispute = dispute,
                Raw = o["raw"]?.DeepClone(),
            };
        }
        catch (Exception error) when (error is not EgypayException { Code: ErrorCode.Framework })
        {
            throw Errors.Framework("stored webhook event: " + error.Message);
        }
    }
}
