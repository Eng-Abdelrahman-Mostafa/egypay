using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>The signals a customer's country is resolved from.</summary>
public sealed record CountrySignals
{
    /// <summary>What the application knows (a profile setting, verified KYC).</summary>
    public string? Explicit { get; init; }

    /// <summary>The billing address's country.</summary>
    public string? Billing { get; init; }

    /// <summary>A trusted edge's IP country header (XX = unknown and T1 = Tor count as absent).</summary>
    public string? Ip { get; init; }

    /// <summary>An E.164 phone number (+20… → EG) or a country code.</summary>
    public string? Phone { get; init; }

    /// <summary>No signals.</summary>
    public static CountrySignals Empty => new();

    /// <summary>
    /// Reads the IP country from the one header <paramref name="edge"/> sets. Call it only when the
    /// application runs behind that edge and its origin accepts traffic from the edge alone.
    /// </summary>
    public static CountrySignals FromHeaders(IEnumerable<KeyValuePair<string, string>> headers, TrustedEdge edge)
    {
        var wanted = edge.Header();
        foreach (var (name, value) in headers)
        {
            if (Ascii.EqualFold(name, wanted))
            {
                return new CountrySignals { Ip = value };
            }
        }
        return Empty;
    }
}

/// <summary>An edge (CDN) that sets a country header.</summary>
public enum TrustedEdge
{
    /// <summary>Sets CF-IPCountry.</summary>
    Cloudflare,

    /// <summary>Sets X-Vercel-IP-Country.</summary>
    Vercel,

    /// <summary>Sets CloudFront-Viewer-Country.</summary>
    CloudFront,
}

/// <summary>Which signal decided customer.country.</summary>
public enum CountrySource
{
    Explicit,
    Billing,
    Phone,
    Ip,
}

/// <summary>Wire names and helpers of the country types.</summary>
public static class Countries
{
    private static readonly string[] SourceNames = ["explicit", "billing", "phone", "ip"];

    /// <summary>The default precedence: explicit, billing, phone, IP.</summary>
    public static readonly IReadOnlyList<CountrySource> DefaultPrecedence = [CountrySource.Explicit, CountrySource.Billing, CountrySource.Phone, CountrySource.Ip];

    /// <summary>The header the edge sets (lower case).</summary>
    public static string Header(this TrustedEdge e) => e switch
    {
        TrustedEdge.Vercel => "x-vercel-ip-country",
        TrustedEdge.CloudFront => "cloudfront-viewer-country",
        _ => "cf-ipcountry",
    };

    public static string Wire(this CountrySource s) => SourceNames[(int)s];

    /// <summary>Parses a wire name.</summary>
    public static CountrySource? ParseSource(string text) =>
        Array.IndexOf(SourceNames, text) is var i and >= 0 ? (CountrySource)i : null;

    /// <summary>An ISO 3166-1 alpha-2 code, upper-cased, or null when malformed or XX.</summary>
    public static string? Normalize(string text)
    {
        var code = Ascii.Upper(Ascii.Trim(text));
        if (code.Length != 2 || !code.All(c => c is >= 'A' and <= 'Z') || code == "XX")
        {
            return null;
        }
        return code;
    }

    /// <summary>Calling codes that belong to one country (ITU-T E.164 assignments).</summary>
    private static readonly (string Code, string Country)[] CallingCodes =
    [
        ("20", "EG"), ("212", "MA"), ("213", "DZ"), ("216", "TN"), ("218", "LY"), ("249", "SD"),
        ("27", "ZA"), ("30", "GR"), ("31", "NL"), ("32", "BE"), ("33", "FR"), ("34", "ES"),
        ("36", "HU"), ("39", "IT"), ("40", "RO"), ("41", "CH"), ("43", "AT"), ("44", "GB"),
        ("45", "DK"), ("46", "SE"), ("47", "NO"), ("48", "PL"), ("49", "DE"), ("52", "MX"),
        ("55", "BR"), ("60", "MY"), ("61", "AU"), ("62", "ID"), ("63", "PH"), ("64", "NZ"),
        ("65", "SG"), ("66", "TH"), ("81", "JP"), ("82", "KR"), ("84", "VN"), ("86", "CN"),
        ("90", "TR"), ("91", "IN"), ("92", "PK"), ("234", "NG"), ("254", "KE"), ("351", "PT"),
        ("353", "IE"), ("358", "FI"), ("961", "LB"), ("962", "JO"), ("963", "SY"), ("964", "IQ"),
        ("965", "KW"), ("966", "SA"), ("967", "YE"), ("968", "OM"), ("970", "PS"), ("971", "AE"),
        ("973", "BH"), ("974", "QA"),
    ];

    /// <summary>
    /// The country of an E.164 number for calling codes that name one country (+1 is shared, so it
    /// is never derived). A two-letter code is taken as it is.
    /// </summary>
    public static string? PhoneCountry(string phone)
    {
        var trimmed = Ascii.Trim(phone);
        if (Ascii.ByteLength(trimmed) == 2)
        {
            return Normalize(trimmed);
        }
        string rest;
        if (trimmed.StartsWith('+'))
        {
            rest = trimmed[1..];
        }
        else if (trimmed.StartsWith("00", StringComparison.Ordinal))
        {
            rest = trimmed[2..];
        }
        else
        {
            return null;
        }
        var d = new string(rest.Where(char.IsAsciiDigit).ToArray());
        if (d.Length < 7)
        {
            return null;
        }
        foreach (var length in new[] { 3, 2, 1 })
        {
            var prefix = d[..length];
            foreach (var (cc, country) in CallingCodes)
            {
                if (cc == prefix)
                {
                    return country;
                }
            }
        }
        return null;
    }

    /// <summary>Resolves customer.country: the first well-formed signal in precedence wins.</summary>
    public static CountryResolution Resolve(CountrySignals signals, IReadOnlyList<CountrySource> precedence)
    {
        var ipRaw = signals.Ip is not null ? Ascii.Upper(Ascii.Trim(signals.Ip)) : null;
        var values = new Dictionary<CountrySource, string?>();
        if (ipRaw is not null && ipRaw != "T1")
        {
            values[CountrySource.Ip] = Normalize(ipRaw);
        }
        if (signals.Explicit is not null)
        {
            values[CountrySource.Explicit] = Normalize(signals.Explicit);
        }
        if (signals.Billing is not null)
        {
            values[CountrySource.Billing] = Normalize(signals.Billing);
        }
        if (signals.Phone is not null)
        {
            values[CountrySource.Phone] = PhoneCountry(signals.Phone);
        }
        var resolution = new CountryResolution { IpAnonymous = ipRaw == "T1" };
        foreach (var source in DefaultPrecedence)
        {
            resolution.Signals[source.Wire()] = values.GetValueOrDefault(source);
        }
        foreach (var source in precedence)
        {
            if (values.GetValueOrDefault(source) is { } v)
            {
                resolution.Value = v;
                resolution.Source = source;
                break;
            }
        }
        return resolution;
    }
}

/// <summary>The resolved country and where it came from; signals are kept as country codes only.</summary>
public sealed class CountryResolution
{
    /// <summary>customer.country, when any signal was well-formed.</summary>
    public string? Value { get; set; }

    /// <summary>The signal it came from.</summary>
    public CountrySource? Source { get; set; }

    /// <summary>Each signal, normalised (null when missing or malformed), by wire name.</summary>
    public Dictionary<string, string?> Signals { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The IP signal was T1 (Tor).</summary>
    public bool IpAnonymous { get; set; }

    /// <summary>The JSON form.</summary>
    public JsonObject ToJson()
    {
        var signals = new JsonObject();
        foreach (var (k, v) in Signals)
        {
            signals[k] = v;
        }
        return new JsonObject { ["value"] = Value, ["source"] = Source?.Wire(), ["signals"] = signals, ["ip_anonymous"] = IpAnonymous };
    }

    /// <summary>Reads the JSON form (lenient: anything missing is empty).</summary>
    public static CountryResolution FromJson(JsonNode? value)
    {
        var o = new CountryResolution();
        if (value is not JsonObject m)
        {
            return o;
        }
        o.Value = Facts.DecodeString(m["value"], "country.value");
        var source = Facts.DecodeString(m["source"], "country.source");
        o.Source = source is null ? null : Countries.ParseSource(source);
        foreach (var (k, v) in Facts.DecodeMap(m["signals"], "country.signals", Facts.DecodeString))
        {
            o.Signals[k] = v;
        }
        o.IpAnonymous = Facts.DecodeBool(m["ip_anonymous"], "country.ip_anonymous", false);
        return o;
    }
}

/// <summary>The kind of a normalised attribute value.</summary>
public enum AttrKind
{
    Text,
    Bool,
    Set,
    Money,
}

/// <summary>A normalised attribute value.</summary>
public sealed record AttrValue(AttrKind Kind, string Text = "", bool Flag = false, IReadOnlyList<string>? Set = null, Money Money = default)
{
    public static AttrValue? OfText(string? s) => s is null ? null : new AttrValue(AttrKind.Text, Text: s);

    public static AttrValue? OfBool(bool? b) => b is null ? null : new AttrValue(AttrKind.Bool, Flag: b.Value);

    public static AttrValue OfSet(IReadOnlyList<string> set) => new(AttrKind.Set, Set: set);

    public static AttrValue OfMoney(Money m) => new(AttrKind.Money, Money: m);

    /// <summary>The trace form.</summary>
    public JsonNode? ToJson() => Kind switch
    {
        AttrKind.Bool => Flag,
        AttrKind.Set => Json.StringArray(Set ?? []),
        AttrKind.Money => Money.ToJson(),
        _ => Text,
    };
}

/// <summary>Everything a rule can test about a checkout.</summary>
public sealed class RoutingContext(Money amount)
{
    /// <summary>The base amount (the intent's).</summary>
    public Money Amount { get; set; } = amount;

    /// <summary>The requested method kinds (empty: any).</summary>
    public List<string> Methods { get; set; } = [];

    public CountrySignals CountrySignals { get; set; } = CountrySignals.Empty;

    /// <summary>The signal precedence (null: explicit, billing, phone, IP).</summary>
    public List<CountrySource>? CountryPrecedence { get; set; }

    /// <summary>customer.id.</summary>
    public string? CustomerId { get; set; }

    /// <summary>customer.groups (a set: sorted, unique).</summary>
    public List<string> Groups { get; set; } = [];

    /// <summary>customer.returning.</summary>
    public bool? Returning { get; set; }

    /// <summary>The owner key ("" = central); filled by egypay.</summary>
    public string? Scope { get; set; }

    /// <summary>tenant.id, tenant.plan, tenant.type.</summary>
    public Dictionary<string, string> Tenant { get; set; } = new(StringComparer.Ordinal);

    /// <summary>web, mobile, pos, api, admin, ….</summary>
    public string? Channel { get; set; }

    /// <summary>course, subscription, top_up, ….</summary>
    public string? Purpose { get; set; }

    public bool? OnBehalfOf { get; set; }

    /// <summary>metadata.&lt;key&gt; (string values only).</summary>
    public Dictionary<string, string> Metadata { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The attributes a rule may name (metadata.&lt;key&gt; aside).</summary>
    public static readonly IReadOnlyList<string> Attributes =
    [
        "customer.country", "customer.id", "customer.groups", "customer.returning", "billing.country", "ip.country",
        "ip.anonymous", "phone.country", "currency", "amount", "methods", "scope", "tenant.id", "tenant.plan",
        "tenant.type", "channel", "purpose", "on_behalf_of", "now",
    ];

    /// <summary>Attributes known only after the provider reports them: never routing inputs.</summary>
    public static readonly IReadOnlyList<string> PostHocAttributes = ["card.bin_country", "payer.country"];

    /// <summary>
    /// The context a checkout request implies: its amount, methods, customer id and country (as
    /// the explicit signal), on-behalf-of and string metadata.
    /// </summary>
    public static RoutingContext FromRequest(CheckoutRequest request)
    {
        var c = new RoutingContext(request.Amount);
        foreach (var method in request.Methods)
        {
            c.Methods.Add(method.Type);
        }
        var customer = request.Customer;
        if (!string.IsNullOrEmpty(customer.Id))
        {
            c.CustomerId = customer.Id;
        }
        if (!string.IsNullOrEmpty(customer.Country))
        {
            c.CountrySignals = c.CountrySignals with { Explicit = customer.Country };
        }
        if (request.OnBehalfOf is not null)
        {
            c.OnBehalfOf = request.OnBehalfOf.Length > 0;
        }
        c.Metadata = StringMetadata(request.Metadata);
        return c;
    }

    /// <summary>The string values of request metadata (others are absent to rules).</summary>
    public static Dictionary<string, string> StringMetadata(JsonObject? metadata)
    {
        var o = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (k, v) in metadata ?? [])
        {
            if (Json.AsString(v) is { } s)
            {
                o[k] = s;
            }
        }
        return o;
    }

    /// <summary>
    /// Parses the language-neutral context document (spec/schemas/routing-context.schema.json);
    /// invalid_request when it doesn't match the schema.
    /// </summary>
    public static RoutingContext FromSpec(JsonNode? value)
    {
        static EgypayException Invalid(string what) => Errors.InvalidRequest($"routing context: {what}");
        if (value is not JsonObject obj)
        {
            throw Invalid("not an object");
        }
        if (!obj.ContainsKey("amount"))
        {
            throw Invalid("`amount` is required");
        }
        var amountObject = obj["amount"] as JsonObject ?? [];
        var rawMinor = amountObject.TryGetPropertyValue("minor", out var rm) ? rm : null;
        long minor;
        if (Json.AsString(rawMinor) is { } ms)
        {
            minor = Ascii.ParseInt64(ms) ?? throw Invalid("bad `amount.minor`");
        }
        else if (Json.NumberSource(rawMinor) is { } mn)
        {
            minor = Ascii.ParseInt64(mn) ?? throw Invalid("bad `amount.minor`");
        }
        else
        {
            throw Invalid("`amount.minor` is required");
        }
        var code = Json.AsString(amountObject["currency"]) ?? throw Invalid("`amount.currency` is required");
        var c = new RoutingContext(new Money(minor, Currencies.Parse(code)));
        static List<string> Strs(JsonNode? v) => v is JsonArray a ? a.Select(Json.AsString).Where(s => s is not null).Select(s => s!).ToList() : [];
        static bool? Boolean(JsonNode? v) => Json.Kind(v) switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            _ => null,
        };
        static JsonNode? Field(JsonNode? m, string key) => m is JsonObject o && o.TryGetPropertyValue(key, out var v) ? v : null;
        c.Methods = Strs(obj["methods"]);
        if (obj.TryGetPropertyValue("country_signals", out var signals))
        {
            c.CountrySignals = new CountrySignals
            {
                Explicit = Json.AsString(Field(signals, "explicit")),
                Billing = Json.AsString(Field(signals, "billing")),
                Ip = Json.AsString(Field(signals, "ip")),
                Phone = Json.AsString(Field(signals, "phone")),
            };
        }
        if (obj.TryGetPropertyValue("country_precedence", out var precedence))
        {
            var list = new List<CountrySource>();
            foreach (var name in Strs(precedence))
            {
                list.Add(Countries.ParseSource(name) ?? throw Invalid("unknown country signal `" + name + "`"));
            }
            c.CountryPrecedence = list;
        }
        if (obj.TryGetPropertyValue("customer", out var customer))
        {
            c.CustomerId = Json.AsString(Field(customer, "id"));
            c.Groups = Ascii.SortedSet(Strs(Field(customer, "groups")));
            c.Returning = Boolean(Field(customer, "returning"));
        }
        c.Scope = Json.AsString(obj["scope"]);
        if (obj["tenant"] is JsonObject tenant)
        {
            c.Tenant = StringMetadata(tenant);
        }
        c.Channel = Json.AsString(obj["channel"]);
        c.Purpose = Json.AsString(obj["purpose"]);
        c.OnBehalfOf = Boolean(obj["on_behalf_of"]);
        if (obj["metadata"] is JsonObject metadata)
        {
            c.Metadata = StringMetadata(metadata);
        }
        return c;
    }

    /// <summary>Sets the country signals.</summary>
    public RoutingContext WithCountrySignals(CountrySignals signals)
    {
        CountrySignals = signals;
        return this;
    }

    /// <summary>Sets the explicit country.</summary>
    public RoutingContext WithCountry(string country)
    {
        CountrySignals = CountrySignals with { Explicit = country };
        return this;
    }

    /// <summary>Sets the signal precedence.</summary>
    public RoutingContext WithCountryPrecedence(params CountrySource[] precedence)
    {
        CountryPrecedence = [.. precedence];
        return this;
    }

    /// <summary>Adds a customer group.</summary>
    public RoutingContext WithGroup(string group)
    {
        Groups = Ascii.SortedSet([.. Groups, group]);
        return this;
    }

    /// <summary>Sets customer.returning.</summary>
    public RoutingContext WithReturning(bool returning)
    {
        Returning = returning;
        return this;
    }

    /// <summary>Sets channel.</summary>
    public RoutingContext WithChannel(string channel)
    {
        Channel = channel;
        return this;
    }

    /// <summary>Sets purpose.</summary>
    public RoutingContext WithPurpose(string purpose)
    {
        Purpose = purpose;
        return this;
    }

    /// <summary>Sets the requested method kinds.</summary>
    public RoutingContext WithMethods(params string[] methods)
    {
        Methods = [.. methods];
        return this;
    }

    /// <summary>
    /// Sets a free attribute: tenant.plan, tenant.type, tenant.id, customer.id, channel, purpose or
    /// metadata.&lt;key&gt;.
    /// </summary>
    public RoutingContext WithAttribute(string name, string value)
    {
        if (name.StartsWith("tenant.", StringComparison.Ordinal))
        {
            Tenant[name["tenant.".Length..]] = value;
        }
        else if (name.StartsWith("metadata.", StringComparison.Ordinal))
        {
            Metadata[name["metadata.".Length..]] = value;
        }
        else
        {
            switch (name)
            {
                case "customer.id":
                    CustomerId = value;
                    break;
                case "channel":
                    Channel = value;
                    break;
                case "purpose":
                    Purpose = value;
                    break;
            }
        }
        return this;
    }

    /// <summary>The context's resolved country.</summary>
    public CountryResolution ResolveCountry() => Countries.Resolve(CountrySignals, CountryPrecedence ?? Countries.DefaultPrecedence);

    /// <summary>
    /// The attribute's value, normalised for comparison (country and currency codes upper-cased;
    /// methods, channel and purpose lower-cased; everything else exact). null = missing.
    /// </summary>
    public AttrValue? Value(string attribute, CountryResolution country)
    {
        static AttrValue? Lower(string? s) => string.IsNullOrEmpty(s) ? null : new AttrValue(AttrKind.Text, Text: Ascii.Lower(Ascii.Trim(s)));
        AttrValue? Signal(string name) => AttrValue.OfText(country.Signals.GetValueOrDefault(name));
        switch (attribute)
        {
            case "customer.country":
                return AttrValue.OfText(country.Value);
            case "billing.country":
                return Signal("billing");
            case "ip.country":
                return Signal("ip");
            case "phone.country":
                return Signal("phone");
            case "ip.anonymous":
                return AttrValue.OfBool(country.IpAnonymous);
            case "customer.id":
                return AttrValue.OfText(CustomerId);
            case "customer.groups":
                return Groups.Count == 0 ? null : AttrValue.OfSet(Ascii.SortedSet(Groups));
            case "customer.returning":
                return AttrValue.OfBool(Returning);
            case "currency":
                return AttrValue.OfText(Amount.Currency);
            case "amount":
                return AttrValue.OfMoney(Amount);
            case "methods":
                {
                    var set = Methods.Select(raw => Ascii.Lower(Ascii.Trim(raw))).Where(m => m.Length > 0).ToList();
                    return set.Count == 0 ? null : AttrValue.OfSet(Ascii.SortedSet(set));
                }
            case "scope":
                return AttrValue.OfText(Scope);
            case "tenant.id":
            case "tenant.plan":
            case "tenant.type":
                return AttrValue.OfText(Tenant.GetValueOrDefault(attribute["tenant.".Length..]));
            case "channel":
                return Lower(Channel);
            case "purpose":
                return Lower(Purpose);
            case "on_behalf_of":
                return AttrValue.OfBool(OnBehalfOf);
        }
        if (attribute.StartsWith("metadata.", StringComparison.Ordinal) && Metadata.TryGetValue(attribute["metadata.".Length..], out var mv))
        {
            return AttrValue.OfText(mv);
        }
        return null;
    }

    /// <summary>
    /// The context as stored on an intent: the customer id, metadata and raw signals are dropped
    /// (the trace keeps only the attribute names conditions referenced and country codes).
    /// </summary>
    public JsonObject Redacted()
    {
        var country = ResolveCountry();
        var o = new JsonObject { ["amount"] = Amount.ToJsonNumber(), ["currency"] = Amount.Currency };
        if (country.Value is not null)
        {
            o["customer.country"] = country.Value;
        }
        if (Methods.Count > 0)
        {
            o["methods"] = Json.StringArray(Methods);
        }
        if (Groups.Count > 0)
        {
            o["customer.groups"] = Json.StringArray(Ascii.SortedSet(Groups));
        }
        if (Channel is not null)
        {
            o["channel"] = Channel;
        }
        if (Purpose is not null)
        {
            o["purpose"] = Purpose;
        }
        foreach (var (k, v) in Tenant)
        {
            o["tenant." + k] = v;
        }
        return o;
    }

    /// <summary>Whether attribute is in the vocabulary.</summary>
    public static bool IsAttribute(string attribute)
    {
        if (Attributes.Contains(attribute, StringComparer.Ordinal))
        {
            return true;
        }
        if (!attribute.StartsWith("metadata.", StringComparison.Ordinal))
        {
            return false;
        }
        var key = attribute["metadata.".Length..];
        return key.Length > 0 && key.Length <= 64 && key.All(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '.' or '-');
    }

    /// <summary>Country attributes' operands are upper-cased country codes.</summary>
    public static bool IsCountryAttribute(string attribute) =>
        attribute is "customer.country" or "billing.country" or "ip.country" or "phone.country";

    /// <summary>Attributes compared lower-cased.</summary>
    public static bool IsLowercaseAttribute(string attribute) => attribute is "methods" or "channel" or "purpose";

    /// <summary>Attributes whose actual value the trace never records.</summary>
    public static bool IsRedactedAttribute(string attribute) =>
        attribute == "customer.id" || attribute.StartsWith("metadata.", StringComparison.Ordinal);
}
