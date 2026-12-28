using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Drivers;

/// <summary>Paymob's legacy Accept API: order, payment key, then an iframe, wallet or kiosk payment.</summary>
public sealed class PaymobLegacyGateway : GatewayBase
{
    public PaymobLegacyGateway()
        : base("paymob_legacy")
    {
    }

    public override ConfigKeys ConfigKeys => new(
        ["api_key", "hmac_secret"],
        ["integration_ids", "iframe_id", "base_url"],
        ["api_key", "hmac_secret", "integration_ids"]);

    public override Capabilities Capabilities => Paymob.CapabilitiesOf(legacy: true);

    private static async Task<ProviderResponse> PayAsync(Ctx ctx, ProviderHttp http, DriverConfig config, JsonObject source, string token)
    {
        var response = await http.PostJsonAsync(ctx, Paymob.Base(config) + "/api/acceptance/payments/pay", [], new JsonObject
        {
            ["source"] = source,
            ["payment_token"] = token,
        });
        return http.Ensure(response, Paymob.ErrorFields);
    }

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var http = new ProviderHttp(config);
        var method = request.PrimaryMethod ?? PaymentMethod.Card;
        var ids = Paymob.IntegrationIds(config, [method]);
        if (ids.Count == 0)
        {
            throw Errors.NotConfigured(config.Name, "integration_ids");
        }
        var integration = ids[0];
        var token = await Paymob.AuthTokenAsync(ctx, http, config);
        Header[] bearer = [new("Authorization", "Bearer " + token)];
        var orderBody = new JsonObject
        {
            ["auth_token"] = token,
            ["delivery_needed"] = false,
            ["amount_cents"] = request.Amount.Minor,
            ["currency"] = request.Amount.Currency,
            ["merchant_order_id"] = request.Reference,
            ["items"] = Paymob.Items(request.ItemsOrTotal(), legacy: true),
        };
        var order = http.Ensure(await http.PostJsonAsync(ctx, Paymob.Base(config) + "/api/ecommerce/orders", bearer, orderBody), Paymob.ErrorFields);
        var orderId = Json.Text(order.Body, "/id") ?? throw Errors.Decode(config.Name, "the order has no id");
        var keyBody = new JsonObject
        {
            ["auth_token"] = token,
            ["amount_cents"] = request.Amount.Minor,
            ["expiration"] = request.ExpiresIn ?? 3600,
            ["order_id"] = orderId,
            ["billing_data"] = Paymob.BillingData(request),
            ["currency"] = request.Amount.Currency,
            ["integration_id"] = integration,
            ["lock_order_when_paid"] = true,
        };
        var key = http.Ensure(await http.PostJsonAsync(ctx, Paymob.Base(config) + "/api/acceptance/payment_keys", bearer, keyBody), Paymob.ErrorFields);
        var paymentToken = Json.Text(key.Body, "/token") ?? throw Errors.Decode(config.Name, "the payment key response has no token");
        CheckoutAction action;
        var status = PaymentStatus.Pending;
        JsonNode? last;
        switch (method.Type)
        {
            case MethodKind.Wallet:
                {
                    var phone = request.OptionString("wallet_phone") ?? request.Customer.Phone;
                    if (phone.Trim().Length == 0)
                    {
                        throw Errors.InvalidRequest("a wallet payment needs the customer's phone (or the `wallet_phone` option)");
                    }
                    var pay = await PayAsync(ctx, http, config, new JsonObject { ["identifier"] = phone, ["subtype"] = "WALLET" }, paymentToken);
                    var url = Json.FirstText(pay.Body, "/redirect_url", "/iframe_redirection_url")
                        ?? throw Errors.Decode(config.Name, "the wallet response has no redirect_url");
                    action = new CheckoutAction.Redirect(url);
                    status = PaymentStatus.RequiresAction;
                    last = pay.Body;
                    break;
                }
            case MethodKind.Kiosk:
            case MethodKind.FawryReference:
                {
                    var pay = await PayAsync(ctx, http, config, new JsonObject { ["identifier"] = "AGGREGATOR", ["subtype"] = "AGGREGATOR" }, paymentToken);
                    var code = Json.FirstText(pay.Body, "/data/bill_reference", "/bill_reference")
                        ?? throw Errors.Decode(config.Name, "the kiosk response has no bill_reference");
                    action = new CheckoutAction.ReferenceCode(code, "kiosk", null, null);
                    last = pay.Body;
                    break;
                }
            default:
                {
                    var frame = config.Require("iframe_id");
                    action = new CheckoutAction.Iframe($"{Paymob.Base(config)}/api/acceptance/iframes/{frame}?payment_token={paymentToken}");
                    last = key.Body;
                    break;
                }
        }
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = orderId,
            Status = status,
            Action = action,
            Amount = request.Amount,
            RawRequest = http.Redact(new JsonObject { ["order"] = orderBody, ["payment_key"] = keyBody }),
            RawResponse = http.Redact(new JsonObject { ["order"] = order.Body?.DeepClone(), ["payment"] = last?.DeepClone() }),
        };
    }

    public override Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Paymob.InquireOrderAsync(ctx, config, payment);

    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) =>
        Paymob.RefundTransactionAsync(ctx, config, payment, request, authInBody: true);

    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Paymob.VoidTransactionAsync(ctx, config, payment, authInBody: true);

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Paymob.Run(() => Paymob.ParseTransactionCallback(config, request));

    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Paymob.Run(() => Paymob.ParseReturn(config, request));
}
