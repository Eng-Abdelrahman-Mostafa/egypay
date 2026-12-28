using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>The <c>gateway.*</c> operations: drivers against canned provider answers.</summary>
public sealed class GatewayHandlers : IHandlerSet
{
    private static readonly string[] Ops =
    [
        "gateway.capabilities", "gateway.checkout", "gateway.inquire", "gateway.refund", "gateway.void",
        "gateway.capture", "gateway.cancel", "gateway.complete", "gateway.charge_saved",
        "gateway.provider_methods", "gateway.parse_webhook", "gateway.verify_webhook",
        "gateway.claims_webhook", "gateway.verify_return",
    ];

    public void Register(HandlerRegistry r)
    {
        foreach (var op in Ops)
        {
            r.Add(op, (ctx, c) => Execute(ctx, op, c.Input));
        }
    }

    /// <summary>A driver config from its vector form.</summary>
    public static DriverConfig ConfigFromVector(JsonObject value)
    {
        var driver = Str(value, "driver");
        var config = new DriverConfig(driver, OptStr(value, "name") ?? driver);
        if (OptStr(value, "mode") == "live")
        {
            config.Mode = Mode.Live;
        }
        foreach (var (k, v) in Obj(value, "credentials"))
        {
            config.Credential(k, Json.ValueText(v));
        }
        foreach (var (k, v) in Obj(value, "options"))
        {
            config.Option(k, Json.ValueText(v));
        }
        return config;
    }

    /// <summary>An incoming request from its vector form.</summary>
    public static IncomingRequest Incoming(JsonObject value)
    {
        var body = value["body"] is { } b ? Bytes(b) : [];
        var r = IncomingRequest.Post(body);
        if (OptStr(value, "method") is { } method)
        {
            r.Method = method;
        }
        foreach (var (k, v) in Obj(value, "headers"))
        {
            r.WithHeader(k, Json.ValueText(v));
        }
        if (value["query"] is JsonArray query)
        {
            foreach (var p in query)
            {
                var pair = (JsonArray)p!;
                r.WithQuery(Json.ValueText(pair[0]), Json.ValueText(pair[1]));
            }
        }
        return r;
    }

    /// <summary>A payment reference from its vector form.</summary>
    public static PaymentRef PaymentFromVector(JsonNode? value)
    {
        var v = value as JsonObject ?? [];
        return new PaymentRef
        {
            Reference = OptStr(v, "reference") ?? "",
            ProviderReference = OptStr(v, "provider_reference"),
            TransactionId = OptStr(v, "transaction_id"),
            Amount = MoneyOf(v["amount"]),
            SaveCardFor = OptStr(v, "save_card_for"),
        };
    }

    public static RefundRequest RefundFromVector(JsonNode? value)
    {
        var v = value as JsonObject ?? [];
        return new RefundRequest
        {
            Amount = MoneyOf(v["amount"]),
            Reason = OptStr(v, "reason"),
            RefundReference = OptStr(v, "refund_reference") ?? "",
        };
    }

    public static CardToken CardFromVector(JsonNode? value)
    {
        var v = value as JsonObject ?? [];
        int? N(string k) => Json.Kind(v[k]) == System.Text.Json.JsonValueKind.Null ? null : int.Parse(Json.ValueText(v[k]), CultureInfo.InvariantCulture);
        return new CardToken
        {
            Token = OptStr(v, "token") ?? "",
            LastFour = OptStr(v, "last_four"),
            Brand = OptStr(v, "brand"),
            ExpiryMonth = N("expiry_month"),
            ExpiryYear = N("expiry_year"),
            ProviderCustomer = OptStr(v, "provider_customer"),
            Kind = OptStr(v, "kind") ?? "card",
        };
    }

    public static JsonObject CapabilitiesJson(IGateway g)
    {
        var keys = g.ConfigKeys;
        var ack = g.WebhookAck;
        return new JsonObject
        {
            ["name"] = g.Name,
            ["config_keys"] = new JsonObject
            {
                ["secrets"] = Json.StringArray(keys.Secrets),
                ["options"] = Json.StringArray(keys.Options),
                ["required"] = Json.StringArray(keys.Required),
            },
            ["capabilities"] = g.Capabilities.ToJson(),
            ["webhook_tolerance"] = g.WebhookTolerance.ToString(CultureInfo.InvariantCulture),
            ["webhook_ack"] = new JsonObject
            {
                ["status"] = ack.Status.ToString(CultureInfo.InvariantCulture),
                ["content_type"] = ack.ContentType,
                ["body"] = ack.Body,
            },
        };
    }

    private static IGateway Find(string name) =>
        DriverRegistry.Lookup(name) is { } g && g is not NotPortedGateway
            ? g
            : throw new NotPortedException($"driver {name} is not ported yet");

    private static async Task<JsonNode?> Execute(Ctx ctx, string op, JsonObject input)
    {
        var names = new List<string>();
        if (OptStr(input, "driver") is { } d)
        {
            names.Add(d);
        }
        if (input["config"] is JsonObject cfg && OptStr(cfg, "driver") is { } cd)
        {
            names.Add(cd);
        }
        if (input["drivers"] is JsonArray ds)
        {
            names.AddRange(ds.Select(x => Json.ValueText(x)));
        }
        foreach (var name in names)
        {
            Find(name);
        }

        if (op == "gateway.capabilities")
        {
            return CapabilitiesJson(Find(Str(input, "driver")));
        }
        if (op == "gateway.claims_webhook")
        {
            var request = Incoming(Obj(input, "request"));
            var claimed = ((JsonArray)input["drivers"]!).Select(x => Json.ValueText(x)).Where(n => Find(n).ClaimsWebhook(request));
            return new JsonObject { ["claimed_by"] = Json.StringArray(claimed) };
        }
        if (OptStr(input, "now") is { } now)
        {
            ctx = ctx.WithTime(DateTimeOffset.Parse(now, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal));
        }
        var config = ConfigFromVector(Obj(input, "config"));
        var g = Find(config.Driver);
        switch (op)
        {
            case "gateway.parse_webhook":
                return await ResultJson(async () => (await g.ParseWebhookAsync(ctx, config, Incoming(Obj(input, "request")))).ToJson());
            case "gateway.verify_webhook":
                {
                    var keys = new StaticKeyStore();
                    foreach (var (url, path) in Obj(input, "certificates"))
                    {
                        keys.Set(url, File.ReadAllBytes(Path.Combine(Spec, "fixtures", Json.ValueText(path))));
                    }
                    return await ResultJson(async () => (await g.VerifyWebhookAsync(ctx, config, Incoming(Obj(input, "request")), keys)).ToJson());
                }
            case "gateway.verify_return":
                return await ResultJson(async () => (await g.VerifyReturnAsync(ctx, config, Incoming(Obj(input, "request")))).ToJson());
        }
        var fake = VectorTransport.FromVector(input["responses"]);
        ctx = ctx.WithTransport(fake).WithoutRetryWaits();
        PaymentRef Payment() => PaymentFromVector(input["payment"]);
        var output = op switch
        {
            "gateway.checkout" => await ResultJson(async () => (await g.CheckoutAsync(ctx, config, CheckoutRequest.FromJson(input["request"]))).ToJson()),
            "gateway.inquire" => await ResultJson(async () => (await g.InquireAsync(ctx, config, Payment())).ToJson()),
            "gateway.refund" => await ResultJson(async () => (await g.RefundAsync(ctx, config, Payment(), RefundFromVector(input["refund"]))).ToJson()),
            "gateway.void" => await ResultJson(async () => (await g.VoidAsync(ctx, config, Payment())).ToJson()),
            "gateway.capture" => await ResultJson(async () => (await g.CaptureAsync(ctx, config, Payment(), MoneyOf(input["amount"]))).ToJson()),
            "gateway.cancel" => await ResultJson(async () => (await g.CancelAsync(ctx, config, Payment())).ToJson()),
            "gateway.complete" => await ResultJson(async () => (await g.CompleteAsync(ctx, config, Payment())).ToJson()),
            "gateway.charge_saved" => await ResultJson(async () => (await g.ChargeSavedAsync(ctx, config, CheckoutRequest.FromJson(input["request"]), CardFromVector(input["card"]))).ToJson()),
            "gateway.provider_methods" => await ResultJson(async () => Json.Array((await g.ProviderMethodsAsync(ctx, config, MoneyOf(input["amount"]))).Select(m => (JsonNode?)m.ToJson()))),
            _ => throw new InvalidOperationException("unknown operation " + op),
        };
        output["requests"] = Json.Array(fake.Sent.Select(VectorTransport.SentJson).Where(j => !Json.ValueText(j["url"]).EndsWith("/v1/oauth2/token", StringComparison.Ordinal)).Select(j => (JsonNode?)j));
        return output;
    }
}
