using System.Diagnostics;
using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the
/// orders API, <c>x-kashier-signature</c> webhooks and signed redirects.
/// </summary>
/// <remarks>
/// <para>
/// Credentials: <c>secret_key</c> (the <c>Authorization</c> header), <c>api_key</c> (the "Payment
/// API key": the <c>api-key</c> header and the key of every Kashier signature). Options:
/// <c>merchant_id</c>, <c>base_url</c>, <c>fep_url</c>, <c>save_card_mode</c>,
/// <c>token_interaction_source</c>.
/// </para>
/// <para>
/// A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
/// transaction id this driver reports is <c>"{kashierOrderId}:{transactionId}"</c>, or just the
/// order id when Kashier gives no transaction id; without one Kashier refunds the order's pay
/// transaction.
/// </para>
/// <para>
/// Saved cards: a checkout with <c>save_card</c> asks the session to save the card under the
/// customer's id. Once an inquiry finds the payment paid, the card is read from Kashier's
/// transaction record and kept only if the customer's saved-card list holds it. A saved card is
/// charged with the pay-with-token API; such a charge has no session, its provider reference is
/// Kashier's order id.
/// </para>
/// </remarks>
public sealed class KashierGateway : GatewayBase
{
    public KashierGateway()
        : base("kashier")
    {
    }

    public override ConfigKeys ConfigKeys => new(
        ["secret_key", "api_key"],
        ["merchant_id", "base_url", "fep_url", "save_card_mode", "token_interaction_source"],
        ["secret_key", "api_key", "merchant_id"]);

    public override Capabilities Capabilities => new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Webhook, Operation.Return, Operation.ChargeSavedCard],
        Methods = [MethodKind.Card, MethodKind.Wallet, MethodKind.BankInstallments, MethodKind.Bnpl, MethodKind.ApplePay, MethodKind.Meeza, MethodKind.InstaPay],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    /// <summary>Creates a payment session and returns its hosted page.</summary>
    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Kashier.Headers(config);
        var merchantId = config.Require("merchant_id");
        var returnUrl = request.ReturnUrl ?? throw Errors.InvalidRequest("Kashier needs a return URL (merchantRedirect)");
        var seconds = request.ExpiresIn ?? 3600;
        var nowMs = ctx.Now().ToUnixTimeMilliseconds();
        var nowUnix = (long)Math.Floor(nowMs / 1000.0);
        if (seconds > Kashier.MaxUnix - nowUnix)
        {
            throw Errors.InvalidRequest($"the expiry of {seconds} seconds is out of range");
        }
        var expireAt = Kashier.Rfc3339(nowMs + (seconds * 1000));
        var customer = new JsonObject
        {
            ["email"] = request.Customer.Email,
            ["reference"] = request.Customer.Id ?? request.Reference,
        };
        var body = new JsonObject
        {
            ["expireAt"] = expireAt,
            ["maxFailureAttempts"] = 3,
            ["paymentType"] = "credit",
            ["amount"] = request.Amount.Decimal,
            ["currency"] = request.Amount.Currency,
            ["order"] = request.Reference,
            ["merchantId"] = merchantId,
            ["merchantRedirect"] = returnUrl,
            ["type"] = "one-time",
            ["display"] = request.Language,
            ["interactionSource"] = "ECOMMERCE",
            ["customer"] = customer,
            ["metaData"] = Kashier.WithReference(request),
        };
        if (request.WebhookUrl is { } webhook)
        {
            body["serverWebhook"] = webhook;
        }
        if (Kashier.AllowedMethods(request.Methods) is { } methods)
        {
            body["allowedMethods"] = methods;
        }
        if (request.Description is { } description)
        {
            body["description"] = KashierText.Truncate(description, 119);
        }
        if (request.OptionBool("save_card"))
        {
            // Kashier saves the card under the customer reference: it must be the customer's own id,
            // the same one a later charge sends.
            customer["reference"] = Kashier.CustomerReference(request);
            var mode = config.GetOr("save_card_mode", "forced");
            if (mode is not ("forced" or "optional"))
            {
                throw Errors.Config($"Kashier option save_card_mode must be `forced` or `optional`, not `{mode}`");
            }
            body["saveCard"] = mode;
        }
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Kashier.Api(config) + "/v3/payment/sessions", headers, body), Kashier.ErrorFields);
        var session = Json.FirstText(response.Body, "/_id", "/data/_id", "/id") ?? throw Errors.Decode(config.Name, "the session has no _id");
        var link = Json.FirstText(response.Body, "/sessionUrl", "/data/sessionUrl") ?? throw Errors.Decode(config.Name, "the session has no sessionUrl");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = session,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.HostedSession(session, link, null, null),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    /// <summary>
    /// Reads the payment session, or the transaction record of a payment with no session (a
    /// saved-card charge); a paid payment that saves a card reads the saved card too.
    /// </summary>
    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var inquiry = payment.ProviderReference is { } session && !Kashier.IsOrderId(session)
            ? await InquireSessionAsync(ctx, config, payment, session)
            // A saved-card charge (or a charge whose answer was lost): no session to ask.
            : await InquireTransactionAsync(ctx, config, payment);
        if (inquiry.Status is PaymentStatus.Paid or PaymentStatus.Authorized && payment.SaveCardFor is { } customer)
        {
            try
            {
                inquiry = inquiry with { Card = await SavedCardAsync(ctx, config, payment, customer) };
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                Trace.TraceWarning("egypay kashier saved card lookup failed: reference={0} error={1}", payment.Reference, error.Message);
            }
        }
        return inquiry;
    }

    private static async Task<Inquiry> InquireSessionAsync(Ctx ctx, DriverConfig config, PaymentRef payment, string session)
    {
        var headers = Kashier.Headers(config);
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.GetAsync(ctx, Kashier.Api(config) + "/v3/payment/sessions/" + session + "/payment", headers),
            Kashier.ErrorFields);
        var body = response.Body;
        if (body is JsonObject o && o.TryGetPropertyValue("data", out var data))
        {
            body = data;
        }
        var rawStatus = Json.Text(body, "/status") ?? "UNKNOWN";
        // The documented session payment carries Kashier's `orderId` ("NA" until there is one) and no
        // transaction id: a refund then targets the order's pay transaction.
        var order = Json.Text(body, "/kashierOrderId") ?? Json.Text(body, "/orderId");
        if (order is not null && KashierText.AsciiLower(order) == "na")
        {
            order = null;
        }
        return new Inquiry
        {
            Status = Kashier.StatusOf(rawStatus),
            RawStatus = rawStatus,
            Reference = Json.FirstText(body, "/merchantOrderId", "/order") ?? payment.Reference,
            ProviderReference = session,
            TransactionId = Kashier.Composite(order, Json.Text(body, "/transactionId")),
            Amount = Kashier.AmountOf(body, "/amount", Json.Text(body, "/currency")),
            Method = Kashier.MethodOf(body),
            Raw = http.Redact(response.Body),
        };
    }

    /// <summary>
    /// The newest payment transaction Kashier recorded for reference (the transactions API matches
    /// the merchant order id partially: only an exact match counts).
    /// </summary>
    private static async Task<JsonNode?> FindTransactionAsync(Ctx ctx, DriverConfig config, string reference)
    {
        var secret = config.Secret("secret_key");
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.GetAsync(ctx, Kashier.Api(config) + "/v2/aggregator/transactions", [new Header("Authorization", secret)],
            [
                new QueryPair("search", reference),
                new QueryPair("sortType", "-1"),
                new QueryPair("limit", "50"),
            ]),
            Kashier.ErrorFields);
        JsonNode? list = null;
        if (response.Body is JsonObject o)
        {
            list = o.ContainsKey("body") ? o["body"] : o["data"];
        }
        if (list is not JsonArray records)
        {
            return null;
        }
        foreach (var record in records)
        {
            var id = Json.Text(record, "/merchantOrderId");
            if (id is null || id != reference)
            {
                continue;
            }
            var kind = Json.Text(record, "/type");
            if (kind is not null && KashierText.AsciiLower(kind) != "payment")
            {
                continue;
            }
            return record;
        }
        return null;
    }

    /// <summary>Reads a payment with no session (a saved-card charge) from Kashier's transaction record.</summary>
    private static async Task<Inquiry> InquireTransactionAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var record = await FindTransactionAsync(ctx, config, payment.Reference);
        if (record is null)
        {
            // Nothing recorded (yet): neither paid nor failed.
            return new Inquiry { Status = PaymentStatus.Pending, RawStatus = "NOT_FOUND", Reference = payment.Reference };
        }
        return Kashier.TransactionInquiry(record, payment);
    }

    /// <summary>
    /// The card a paid payment saved: the token on Kashier's transaction record, kept only if the
    /// customer's saved-card list holds it (so a one-time token never becomes a saved card).
    /// </summary>
    private static async Task<CardToken?> SavedCardAsync(Ctx ctx, DriverConfig config, PaymentRef payment, string customer)
    {
        var record = await FindTransactionAsync(ctx, config, payment.Reference);
        if (record is null)
        {
            return null;
        }
        var token = Json.Text(record, "/sourceOfFunds/cardInfo/cardDataToken");
        if (token is null)
        {
            return null;
        }
        var apiKey = config.Secret("api_key");
        var merchantId = config.Require("merchant_id");
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.GetAsync(
                ctx,
                Kashier.Fep(config) + "/v3/cards/customer",
                [new Header("Kashier-Hash", Kashier.TokenizationHash(apiKey, merchantId, customer))],
                [new QueryPair("customerReference", customer), new QueryPair("merchantId", merchantId)]),
            Kashier.ErrorFields);
        return Kashier.SavedCardOf(response.Body, token, customer, record);
    }

    /// <summary>
    /// The checkout a pay-with-token answer describes: settled on creation (<c>CAPTURED</c>), held
    /// (<c>AUTHORIZED</c>), waiting for 3-D Secure (<c>AUTHENTICATION_INITIATED</c> with a redirect
    /// URL), or declined.
    /// </summary>
    private static Checkout TokenChargeCheckout(DriverConfig config, CheckoutRequest request, ProviderHttp http, JsonNode sent, JsonNode? body)
    {
        var response = Json.TryPointer(body, "/response", out var r) ? r : null;
        var rawStatus = KashierText.AsciiUpper(Json.Text(response, "/status") ?? Json.Text(body, "/status") ?? "");
        var order = Json.Text(response, "/orderId");
        var redirectUrl = Json.FirstText(response, "/authentication/redirectUrl", "/authentication/redirectURL");
        var awaiting = new CheckoutAction.AwaitApproval("saved_card", null);
        PaymentStatus status;
        CheckoutAction action;
        switch (rawStatus)
        {
            case "CAPTURED":
            case "SUCCESS":
                status = PaymentStatus.Paid;
                action = awaiting;
                break;
            case "AUTHORIZED":
                status = PaymentStatus.Authorized;
                action = awaiting;
                break;
            case "AUTHENTICATION_INITIATED":
            case "PENDING":
            case "INITIATED":
                if (redirectUrl is not null)
                {
                    status = PaymentStatus.RequiresAction;
                    action = new CheckoutAction.Redirect(redirectUrl);
                }
                else
                {
                    status = PaymentStatus.Pending;
                    action = awaiting;
                }
                break;
            case "FAILURE":
            case "FAILED":
            case "DECLINED":
            case "REJECTED":
            case "ERROR":
                // Kashier answered and turned the charge down: nothing was taken.
                throw http.ProviderError(
                    new ProviderResponse { Status = 402, Body = body, IsJson = true, Text = Json.Encode(body) }, Kashier.ErrorFields);
            default:
                // An answer this driver doesn't know: not settled, not refused; reconciliation asks.
                status = PaymentStatus.Pending;
                action = awaiting;
                break;
        }
        // What settles is what Kashier says it charged, not what was asked.
        var amount = request.Amount;
        if (status is PaymentStatus.Paid or PaymentStatus.Authorized)
        {
            amount = Kashier.AmountOf(response, "/amount", Json.Text(response, "/currency"))
                ?? throw Errors.Decode(config.Name, "the token charge answer has no amount");
        }
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = order,
            Status = status,
            Action = action,
            Amount = amount,
            RawRequest = http.Redact(sent),
            RawResponse = http.Redact(body),
        };
    }

    /// <summary>Charges a saved card with the pay-with-token API.</summary>
    public override async Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card)
    {
        var apiKey = config.Secret("api_key");
        var merchantId = config.Require("merchant_id");
        var customer = Kashier.CustomerReference(request);
        var token = card.Token;
        if (token.Length == 0)
        {
            throw Errors.InvalidRequest("an empty Kashier card token");
        }
        var amount = request.Amount.Decimal;
        var currency = request.Amount.Currency;
        var hash = Kashier.OrderHash(apiKey, merchantId, request.Reference, amount, currency, customer);
        var source = config.GetOr("token_interaction_source", "MOTO");
        var reconciliation = new JsonObject();
        if (request.WebhookUrl is { } webhook)
        {
            reconciliation["webhookUrl"] = webhook;
        }
        if (request.ReturnUrl is { } returnUrl)
        {
            reconciliation["merchantRedirect"] = returnUrl;
            reconciliation["redirect"] = true;
        }
        var order = new JsonObject { ["reference"] = request.Reference, ["amount"] = amount, ["currency"] = currency };
        if (request.Description is { } description)
        {
            order["description"] = KashierText.Truncate(description, 119);
        }
        var body = new JsonObject
        {
            ["apiOperation"] = "PAY",
            ["paymentMethod"] = new JsonObject
            {
                ["type"] = "CARD",
                ["card"] = new JsonObject { ["cardToken"] = token, ["enable3DS"] = request.OptionBool("enable_3ds") },
            },
            ["order"] = order,
            ["customer"] = new JsonObject { ["reference"] = customer },
            ["interactionSource"] = source,
            ["reconciliation"] = reconciliation,
            ["metaData"] = Kashier.WithReference(request),
            ["merchantId"] = merchantId,
            ["timestamp"] = ctx.Now().ToUnixTimeMilliseconds().ToString(CultureInfo.InvariantCulture),
        };
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Kashier.Fep(config) + "/v3/orders", [new Header("Kashier-Hash", hash)], body),
            Kashier.ErrorFields);
        return TokenChargeCheckout(config, request, http, body, response.Body);
    }

    private static async Task<OperationResult> OperateAsync(Ctx ctx, DriverConfig config, PaymentRef payment, JsonObject body, JsonObject transaction, Money amount)
    {
        // A saved-card charge settles on creation with only Kashier's order id.
        string target;
        if (!string.IsNullOrEmpty(payment.TransactionId))
        {
            target = payment.TransactionId;
        }
        else if (payment.ProviderReference is { } pr && Kashier.IsOrderId(pr))
        {
            target = pr;
        }
        else
        {
            target = payment.RequireTransactionId(config.Name);
        }
        var order = target;
        var colon = target.IndexOf(':', StringComparison.Ordinal);
        if (colon != -1)
        {
            transaction["targetTransactionId"] = target[(colon + 1)..];
            order = target[..colon];
        }
        body["transaction"] = transaction;
        // No transaction id: Kashier refunds (or voids) the order's pay transaction.
        var secret = config.Secret("secret_key");
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.PutJsonAsync(ctx, Kashier.Fep(config) + "/v3/orders/" + order, [new Header("Authorization", secret)], body),
            Kashier.ErrorFields);
        return new OperationResult
        {
            Status = Kashier.OperationStatusOf(response.Body),
            ProviderId = Json.FirstText(response.Body, "/response/transactionId", "/transactionId"),
            Amount = amount,
            Raw = http.Redact(response.Body),
        };
    }

    /// <summary>Refunds part or all of the order's pay transaction.</summary>
    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) =>
        OperateAsync(
            ctx,
            config,
            payment,
            new JsonObject { ["apiOperation"] = "REFUND", ["reason"] = request.Reason ?? "Refund" },
            new JsonObject { ["amount"] = Json.Number(Json.NumberText(request.Amount.Decimal)) },
            request.Amount);

    /// <summary>Voids the order's pay transaction.</summary>
    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        OperateAsync(ctx, config, payment, new JsonObject { ["apiOperation"] = "VOID" }, [], payment.Amount);

    /// <summary>Verifies and reads an <c>x-kashier-signature</c> webhook.</summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        try
        {
            return Task.FromResult(ParseWebhook(config, request));
        }
        catch (EgypayException error)
        {
            return Task.FromException<WebhookEvent>(error);
        }
    }

    private static WebhookEvent ParseWebhook(DriverConfig config, IncomingRequest request)
    {
        var apiKey = config.Secret("api_key");
        var received = request.Header(Kashier.SignatureHeader) ?? throw Errors.MissingSignature(config.Name);
        var payload = request.Json(config.Name);
        if (payload is not JsonObject o || !o.TryGetPropertyValue("data", out var data))
        {
            throw Errors.Decode(config.Name, "the webhook has no `data`");
        }
        Json.TryPointer(data, "/signatureKeys", out var rawKeys);
        if (rawKeys is not JsonArray { Count: > 0 })
        {
            // Without the signed key list nothing can be verified: fail closed.
            throw Errors.MissingSignature(config.Name);
        }
        var expected = Digests.HmacSha256Hex(apiKey, Kashier.WebhookSignatureString(data));
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        // Everything used to locate or settle the payment must be signed.
        var signed = Kashier.StringKeys(data);
        foreach (var key in Kashier.SignedWebhookKeys)
        {
            if (!signed.Contains(key))
            {
                throw Errors.MissingSignature(config.Name);
            }
        }
        var eventName = KashierText.AsciiLower(Json.Text(payload, "/event") ?? "pay");
        var outcome = KashierText.AsciiUpper(Json.Text(data, "/status") ?? "");
        var kind = WebhookKind.Payment;
        PaymentStatus status;
        var success = outcome == "SUCCESS";
        if (eventName == "refund" && success)
        {
            kind = WebhookKind.Refund;
            status = PaymentStatus.Refunded;
        }
        else if (eventName == "partial_refund" && success)
        {
            kind = WebhookKind.Refund;
            status = PaymentStatus.PartiallyRefunded;
        }
        else if (eventName is "void" or "reversal" && success)
        {
            kind = WebhookKind.Void;
            status = PaymentStatus.Voided;
        }
        else if (eventName is "refund" or "partial_refund")
        {
            // A failed or pending refund/void leaves the payment as it was.
            kind = WebhookKind.Refund;
            status = PaymentStatus.Paid;
        }
        else if (eventName is "void" or "reversal")
        {
            kind = WebhookKind.Void;
            status = PaymentStatus.Paid;
        }
        else if (eventName == "reject" && success)
        {
            // A successful `reject` turns the payment down (an instalment or BNPL application).
            status = PaymentStatus.Failed;
        }
        else if (eventName == "authorize" && success)
        {
            status = PaymentStatus.Authorized;
        }
        else if (success)
        {
            status = PaymentStatus.Paid;
        }
        else if (outcome == "FAILURE")
        {
            status = PaymentStatus.Failed;
        }
        else
        {
            status = Kashier.StatusOf(outcome);
        }
        var transaction = Json.Text(data, "/transactionId") ?? "";
        var providerReference = Json.Text(data, "/kashierOrderId");
        return new WebhookEvent
        {
            Provider = config.Name,
            Kind = kind,
            Status = status,
            RawStatus = eventName + ":" + outcome,
            EventKey = transaction + ":" + eventName + ":" + outcome,
            Reference = Json.Text(data, "/merchantOrderId"),
            ProviderReference = providerReference,
            TransactionId = providerReference is null ? null : providerReference + ":" + transaction,
            Amount = Kashier.AmountOf(data, "/amount", Json.Text(data, "/currency")),
            Method = Kashier.MethodOf(data),
            Raw = Redact.Value(payload, config.SecretValues()),
        };
    }

    /// <summary>Verifies a signed redirect.</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        try
        {
            var apiKey = config.Secret("api_key");
            var fields = request.Fields();
            if (!fields.TryGetValue("signature", out var received))
            {
                throw Errors.MissingSignature(config.Name);
            }
            // Absent is `null`; present but empty stays empty (the docs' sample).
            var message = string.Join('&', Kashier.RedirectFields.Select(key => key + "=" + (fields.TryGetValue(key, out var v) ? v : "null")));
            if (!Digests.HexEq(Digests.HmacSha256Hex(apiKey, message), received))
            {
                throw Errors.InvalidSignature(config.Name);
            }
            return Task.FromResult(new ReturnOutcome
            {
                Reference = fields.TryGetValue("merchantOrderId", out var r) ? r : null,
                ProviderReference = fields.TryGetValue("orderId", out var p) ? p : null,
                Verified = true,
            });
        }
        catch (EgypayException error)
        {
            return Task.FromException<ReturnOutcome>(error);
        }
    }
}
