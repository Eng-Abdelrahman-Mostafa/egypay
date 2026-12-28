using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>The payer.</summary>
public sealed class Customer
{
    public string? Id { get; set; }
    public string FirstName { get; set; } = "";
    public string LastName { get; set; } = "";
    public string Email { get; set; } = "";
    public string Phone { get; set; } = "";
    public string? City { get; set; }
    public string? Street { get; set; }
    public string? Country { get; set; }

    public string FullName => $"{FirstName} {LastName}".Trim();

    public string FirstNameOrNa => FirstName.Trim().Length == 0 ? "NA" : FirstName;

    public string LastNameOrNa => LastName.Trim().Length == 0 ? "NA" : LastName;

    public Customer Clone() => (Customer)MemberwiseClone();

    public JsonObject ToJson() => new()
    {
        ["id"] = Id,
        ["first_name"] = FirstName,
        ["last_name"] = LastName,
        ["email"] = Email,
        ["phone"] = Phone,
        ["city"] = City,
        ["street"] = Street,
        ["country"] = Country,
    };

    public static Customer FromJson(JsonNode? value)
    {
        var c = value as JsonObject ?? [];
        return new Customer
        {
            Id = Json.AsString(c["id"]),
            FirstName = Json.AsString(c["first_name"]) ?? "",
            LastName = Json.AsString(c["last_name"]) ?? "",
            Email = Json.AsString(c["email"]) ?? "",
            Phone = Json.AsString(c["phone"]) ?? "",
            City = Json.AsString(c["city"]),
            Street = Json.AsString(c["street"]),
            Country = Json.AsString(c["country"]),
        };
    }
}

/// <summary>A line item.</summary>
public sealed class Item
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string? Description { get; set; }
    public Money UnitPrice { get; set; }
    public long Quantity { get; set; }

    public long TotalMinor => UnitPrice.Minor * Quantity;

    public JsonObject ToJson() => new()
    {
        ["id"] = Id,
        ["name"] = Name,
        ["description"] = Description,
        ["unit_price"] = UnitPrice.ToJsonNumber(),
        ["quantity"] = Quantity,
    };
}

/// <summary>A checkout request.</summary>
public sealed class CheckoutRequest
{
    public CheckoutRequest(Money amount, string? reference = null)
    {
        Amount = amount;
        Reference = reference ?? References.NewPayment();
    }

    public string Reference { get; set; }
    public Money Amount { get; set; }
    public string? Description { get; set; }
    public Customer Customer { get; set; } = new();
    public List<Item> Items { get; set; } = [];
    public List<PaymentMethod> Methods { get; set; } = [];
    public string? ReturnUrl { get; set; }
    public string? WebhookUrl { get; set; }

    /// <summary><c>ar</c> or <c>en</c>.</summary>
    public string Language { get; set; } = "ar";

    /// <summary>Seconds until the payment expires.</summary>
    public long? ExpiresIn { get; set; }
    public JsonObject Metadata { get; set; } = [];
    public JsonObject Options { get; set; } = [];
    public string? IdempotencyKey { get; set; }
    public string? OnBehalfOf { get; set; }

    /// <summary>A copy (metadata and options deep-copied).</summary>
    public CheckoutRequest Clone()
    {
        var copy = (CheckoutRequest)MemberwiseClone();
        copy.Customer = Customer.Clone();
        copy.Items = [.. Items];
        copy.Methods = [.. Methods];
        copy.Metadata = (JsonObject)Metadata.DeepClone();
        copy.Options = (JsonObject)Options.DeepClone();
        return copy;
    }

    /// <summary>A string option, when set and not blank.</summary>
    public string? OptionString(string key) =>
        Json.AsString(Options[key]) is { } s && s.Trim().Length > 0 ? s : null;

    /// <summary>A boolean option.</summary>
    public bool OptionBool(string key) => Json.IsTrue(Options[key]);

    public PaymentMethod? PrimaryMethod => Methods.Count > 0 ? Methods[0] : null;

    public string DescriptionOr(string fallback) => Description ?? fallback;

    /// <summary>The items, or one item for the whole amount.</summary>
    public IReadOnlyList<Item> ItemsOrTotal()
    {
        if (Items.Count > 0)
        {
            return Items;
        }
        return [new Item { Id = Reference, Name = DescriptionOr("Payment " + Reference), UnitPrice = Amount, Quantity = 1 }];
    }

    /// <summary>Validate: positive amount, 1–64 byte reference, items adding up.</summary>
    public void Validate()
    {
        if (Amount.Minor <= 0)
        {
            throw Errors.InvalidRequest($"the amount must be positive, got {Amount}");
        }
        if (Reference.Trim().Length == 0 || Encoding.UTF8.GetByteCount(Reference) > 64)
        {
            throw Errors.InvalidRequest("the reference must be 1 to 64 characters");
        }
        if (Items.Count > 0)
        {
            long total = 0;
            foreach (var item in Items)
            {
                if (item.UnitPrice.Currency != Amount.Currency)
                {
                    throw Errors.InvalidRequest("every item must be in the payment's currency");
                }
                total += item.TotalMinor;
            }
            if (total != Amount.Minor)
            {
                throw Errors.InvalidRequest($"the items add up to {total} minor units, the amount is {Amount.Minor}");
            }
        }
    }

    /// <summary>The JSON form (the vectors' and the HTTP API's).</summary>
    public JsonObject ToJson() => new()
    {
        ["reference"] = Reference,
        ["amount"] = Amount.ToJsonNumber(),
        ["description"] = Description,
        ["customer"] = Customer.ToJson(),
        ["items"] = Json.Array(Items.Select(i => (JsonNode?)i.ToJson())),
        ["methods"] = Json.Array(Methods.Select(m => (JsonNode?)m.ToJson())),
        ["return_url"] = ReturnUrl,
        ["webhook_url"] = WebhookUrl,
        ["language"] = Language,
        ["expires_in"] = ExpiresIn,
        ["metadata"] = Metadata.DeepClone(),
        ["options"] = Options.DeepClone(),
        ["idempotency_key"] = IdempotencyKey,
        ["on_behalf_of"] = OnBehalfOf,
    };

    /// <summary>Parse the JSON form. Throws <see cref="FormatException"/> on a malformed request.</summary>
    public static CheckoutRequest FromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new FormatException("a checkout request must be an object");
        }
        var language = Json.AsString(o["language"]) ?? "ar";
        if (language is not ("ar" or "en"))
        {
            throw new FormatException($"unknown language \"{language}\"");
        }
        var items = new List<Item>();
        if (o["items"] is JsonArray rawItems)
        {
            foreach (var raw in rawItems)
            {
                var i = raw as JsonObject ?? [];
                items.Add(new Item
                {
                    Id = Json.AsString(i["id"]) ?? "",
                    Name = Json.AsString(i["name"]) ?? "",
                    Description = Json.AsString(i["description"]),
                    UnitPrice = Money.FromJson(i["unit_price"]),
                    Quantity = long.Parse(Json.ValueText(i["quantity"]) is { Length: > 0 } q ? q : "0", CultureInfo.InvariantCulture),
                });
            }
        }
        var methods = o["methods"] is JsonArray rawMethods ? rawMethods.Select(PaymentMethod.Parse).ToList() : [];
        var expires = o["expires_in"];
        return new CheckoutRequest(Money.FromJson(o["amount"]), Json.AsString(o["reference"]))
        {
            Description = Json.AsString(o["description"]),
            Customer = Customer.FromJson(o["customer"]),
            Items = items,
            Methods = methods,
            ReturnUrl = Json.AsString(o["return_url"]),
            WebhookUrl = Json.AsString(o["webhook_url"]),
            Language = language,
            ExpiresIn = Json.Kind(expires) is JsonValueKind.Null ? null : long.Parse(Json.ValueText(expires), CultureInfo.InvariantCulture),
            Metadata = o["metadata"] is JsonObject meta ? (JsonObject)meta.DeepClone() : [],
            Options = o["options"] is JsonObject opts ? (JsonObject)opts.DeepClone() : [],
            IdempotencyKey = Json.AsString(o["idempotency_key"]),
            OnBehalfOf = Json.AsString(o["on_behalf_of"]),
        };
    }
}

/// <summary>Random, unguessable references.</summary>
public static class References
{
    private const string Alphabet = "abcdefghijklmnopqrstuvwxyz234567";

    /// <summary>n random characters of the lower-case base32 alphabet.</summary>
    public static string RandomToken(int n)
    {
        var bytes = RandomNumberGenerator.GetBytes(n);
        var chars = new char[n];
        for (var i = 0; i < n; i++)
        {
            chars[i] = Alphabet[bytes[i] % Alphabet.Length];
        }
        return new string(chars);
    }

    /// <summary>A fresh payment reference: <c>pay_</c> + 24 random characters.</summary>
    public static string NewPayment() => "pay_" + RandomToken(24);

    /// <summary>A fresh refund reference: <c>ref_</c> + 24 random characters.</summary>
    public static string NewRefund() => "ref_" + RandomToken(24);

    /// <summary>A fresh intent reference: <c>pi_</c> + 24 random characters.</summary>
    public static string NewIntent() => "pi_" + RandomToken(24);
}

/// <summary>What the frontend does next (R7): exactly one action per checkout.</summary>
public abstract record CheckoutAction
{
    /// <summary>The action's type name.</summary>
    public abstract string Type { get; }

    /// <summary>The URL the payer goes to, for redirect, iframe and hosted session actions.</summary>
    public virtual string? Link => null;

    /// <summary>The JSON form.</summary>
    public abstract JsonObject ToJson();

    /// <summary>Parse the JSON form.</summary>
    public static CheckoutAction FromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new FormatException("an action must be an object");
        }
        string S(string k) => Json.AsString(o[k]) ?? "";
        string? N(string k) => Json.AsString(o[k]);
        return Json.AsString(o["type"]) switch
        {
            "redirect" => new Redirect(S("url")),
            "iframe" => new Iframe(S("url")),
            "hosted_session" => new HostedSession(S("session_id"), S("url"), N("script_url"), N("public_key")),
            "lightbox" => new Lightbox(S("script_url"), o["params"] is JsonObject p ? (JsonObject)p.DeepClone() : []),
            "reference_code" => new ReferenceCode(S("code"), S("network"), N("expires_at"), N("qr_code")),
            "await_approval" => new AwaitApproval(S("channel"), N("qr_code")),
            var t => throw new FormatException($"unknown checkout action \"{t}\""),
        };
    }

    public sealed record Redirect(string Url) : CheckoutAction
    {
        public override string Type => "redirect";
        public override string? Link => Url;
        public override JsonObject ToJson() => new() { ["type"] = Type, ["url"] = Url };
    }

    public sealed record Iframe(string Url) : CheckoutAction
    {
        public override string Type => "iframe";
        public override string? Link => Url;
        public override JsonObject ToJson() => new() { ["type"] = Type, ["url"] = Url };
    }

    public sealed record HostedSession(string SessionId, string Url, string? ScriptUrl, string? PublicKey) : CheckoutAction
    {
        public override string Type => "hosted_session";
        public override string? Link => Url;
        public override JsonObject ToJson() => new()
        {
            ["type"] = Type,
            ["session_id"] = SessionId,
            ["url"] = Url,
            ["script_url"] = ScriptUrl,
            ["public_key"] = PublicKey,
        };
    }

    public sealed record Lightbox(string ScriptUrl, JsonObject Params) : CheckoutAction
    {
        public override string Type => "lightbox";
        public override JsonObject ToJson() => new() { ["type"] = Type, ["script_url"] = ScriptUrl, ["params"] = Params.DeepClone() };
    }

    public sealed record ReferenceCode(string Code, string Network, string? ExpiresAt, string? QrCode) : CheckoutAction
    {
        public override string Type => "reference_code";
        public override JsonObject ToJson() => new()
        {
            ["type"] = Type,
            ["code"] = Code,
            ["network"] = Network,
            ["expires_at"] = ExpiresAt,
            ["qr_code"] = QrCode,
        };
    }

    public sealed record AwaitApproval(string Channel, string? QrCode) : CheckoutAction
    {
        public override string Type => "await_approval";
        public override JsonObject ToJson() => new() { ["type"] = Type, ["channel"] = Channel, ["qr_code"] = QrCode };
    }
}

/// <summary>A started checkout.</summary>
public sealed class Checkout
{
    public required string Provider { get; init; }
    public required string Reference { get; init; }
    public string? ProviderReference { get; init; }
    public PaymentStatus Status { get; init; }
    public required CheckoutAction Action { get; init; }
    public Money Amount { get; init; }

    /// <summary>The request sent to the provider, redacted.</summary>
    public JsonNode? RawRequest { get; init; }

    /// <summary>The provider's answer, redacted.</summary>
    public JsonNode? RawResponse { get; init; }

    /// <summary>The vector form (raw payloads left out).</summary>
    public JsonObject ToJson() => new()
    {
        ["provider"] = Provider,
        ["reference"] = Reference,
        ["provider_reference"] = ProviderReference,
        ["status"] = Status.Wire(),
        ["action"] = Action.ToJson(),
        ["amount"] = Amount.ToJson(),
    };

    /// <summary>What a frontend needs to continue the checkout (plain JSON).</summary>
    public JsonObject Frontend()
    {
        var link = Action.Link;
        return new JsonObject
        {
            ["reference"] = Reference,
            ["provider"] = Provider,
            ["status"] = Status.Wire(),
            ["amount"] = Amount.Decimal,
            ["amount_minor"] = Amount.Minor,
            ["currency"] = Amount.Currency,
            ["link"] = link,
            ["redirect_url"] = link,
            ["payment_link"] = link,
            ["action"] = Action.ToJson(),
        };
    }
}
