using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>Paymob's Intention API.</summary>
public sealed class PaymobGateway : GatewayBase
{
    public PaymobGateway()
        : base("paymob")
    {
    }

    public override ConfigKeys ConfigKeys => new(
        ["secret_key", "api_key", "hmac_secret"],
        ["public_key", "integration_ids", "base_url", "checkout_url"],
        ["secret_key", "public_key", "hmac_secret", "integration_ids"]);

    public override Capabilities Capabilities => Paymob.CapabilitiesOf(legacy: false);

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var publicKey = config.Require("public_key");
        var headers = Paymob.TokenHeader(config);
        var methods = Paymob.IntegrationIds(config, request.Methods);
        var extras = new JsonObject { ["reference"] = request.Reference };
        foreach (var (k, v) in request.Metadata)
        {
            extras[k] = v?.DeepClone();
        }
        var body = new JsonObject
        {
            ["amount"] = request.Amount.Minor,
            ["currency"] = request.Amount.Currency,
            ["payment_methods"] = new JsonArray([.. methods]),
            ["items"] = Paymob.Items(request.ItemsOrTotal(), legacy: false),
            ["billing_data"] = Paymob.BillingData(request),
            ["special_reference"] = request.Reference,
            ["extras"] = extras,
        };
        if (request.WebhookUrl is { } webhook)
        {
            body["notification_url"] = webhook;
        }
        if (request.ReturnUrl is { } returnUrl)
        {
            body["redirection_url"] = returnUrl;
        }
        if (request.ExpiresIn is { } expires)
        {
            body["expiration"] = expires;
        }
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Paymob.Base(config) + "/v1/intention/", headers, body), Paymob.ErrorFields);
        var clientSecret = Json.Text(response.Body, "/client_secret") ?? throw Errors.Decode(config.Name, "the intention has no client_secret");
        var checkoutBase = config.Get("checkout_url") ?? Paymob.Base(config) + "/unifiedcheckout/";
        var url = $"{checkoutBase}?publicKey={Digests.Rfc3986(publicKey)}&clientSecret={Digests.Rfc3986(clientSecret)}";
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = Json.FirstText(response.Body, "/intention_order_id", "/id"),
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.HostedSession(clientSecret, url, null, publicKey),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Paymob.InquireOrderAsync(ctx, config, payment);

    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) =>
        Paymob.RefundTransactionAsync(ctx, config, payment, request, authInBody: false);

    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Paymob.VoidTransactionAsync(ctx, config, payment, authInBody: false);

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Paymob.Run(() => Paymob.ParseTransactionCallback(config, request));

    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Paymob.Run(() => Paymob.ParseReturn(config, request));
}
