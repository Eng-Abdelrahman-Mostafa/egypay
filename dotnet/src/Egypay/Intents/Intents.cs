using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Fees;
using Egypay.Fx;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Routing;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Intents;

/// <summary>The customer's choice in the picker: a gateway, optionally a method, and options for the attempt.</summary>
public sealed record Selection(string Gateway, PaymentMethod? Method = null)
{
    /// <summary>Options for the attempt.</summary>
    public JsonObject Options { get; init; } = [];

    /// <summary>Choose gateway.</summary>
    public static Selection Of(string gateway) => new(gateway);

    /// <summary>Choose a method.</summary>
    public Selection WithMethod(PaymentMethod method) => this with { Method = method };

    /// <summary>Add an option for the attempt.</summary>
    public Selection WithOption(string key, JsonNode? value)
    {
        var options = (JsonObject)Options.DeepClone();
        options[key] = value?.DeepClone();
        return this with { Options = options };
    }
}

/// <summary>One gateway × method the picker offers for an intent.</summary>
public sealed class GatewayOption
{
    public string Gateway { get; set; } = "";
    public string Driver { get; set; } = "";
    public string Label { get; set; } = "";
    public string Logo { get; set; } = "";

    /// <summary>The method kind.</summary>
    public string Method { get; set; } = "";

    /// <summary>What the customer pays (the amount plus the surcharge).</summary>
    public Money Total { get; set; }

    /// <summary>What is added for this gateway and method.</summary>
    public Money Surcharge { get; set; }

    /// <summary>The fees on the total.</summary>
    public required FeeBreakdown Fees { get; set; }

    /// <summary>The gateway's configured limits.</summary>
    public Money? Min { get; set; }
    public Money? Max { get; set; }

    /// <summary>Whether it can be chosen now; <see cref="Reason"/> says why not.</summary>
    public bool Available { get; set; }
    public string? Reason { get; set; }

    /// <summary>The provider's own method, when it lists them.</summary>
    public PaymentMethod? ProviderMethod { get; set; }

    /// <summary>What the provider collects on top of the amount.</summary>
    public Money? ProviderCharge { get; set; }

    /// <summary>The provider's label for the method.</summary>
    public string? ProviderLabel { get; set; }

    /// <summary>The intent's amount when the total is in another currency (rules routing only).</summary>
    public Money? BaseAmount { get; set; }

    /// <summary>The exchange rate used (rules routing only).</summary>
    public ExchangeRate? Rate { get; set; }

    /// <summary>route or picker_only (rules routing only).</summary>
    public Role? Role { get; set; }

    /// <summary>The option as JSON (money with numeric minor units; the rules-only fields when set).</summary>
    public JsonObject ToJson()
    {
        var o = new JsonObject
        {
            ["gateway"] = Gateway,
            ["driver"] = Driver,
            ["label"] = Label,
            ["logo"] = Logo,
            ["method"] = Method,
            ["total"] = Total.ToJsonNumber(),
            ["surcharge"] = Surcharge.ToJsonNumber(),
            ["fees"] = new JsonObject
            {
                ["gross"] = Fees.Gross.ToJsonNumber(),
                ["gateway_cost"] = Fees.GatewayCost.ToJsonNumber(),
                ["commission"] = Fees.Commission.ToJsonNumber(),
                ["net"] = Fees.Net.ToJsonNumber(),
                ["rules"] = Json.StringArray(Fees.Rules),
            },
            ["min"] = Min?.ToJsonNumber(),
            ["max"] = Max?.ToJsonNumber(),
            ["available"] = Available,
            ["reason"] = Reason,
            ["provider_method"] = ProviderMethod?.ToJson(),
            ["provider_charge"] = ProviderCharge?.ToJsonNumber(),
            ["provider_label"] = ProviderLabel,
        };
        if (BaseAmount is { } b)
        {
            o["base_amount"] = b.ToJsonNumber();
        }
        if (Rate is { } r)
        {
            o["rate"] = r.ToJson();
        }
        if (Role is { } role)
        {
            o["role"] = role == Routing.Role.Route ? "route" : "picker_only";
        }
        return o;
    }
}

/// <summary>
/// Payment intents: what is to be paid, before (and across) gateways. Routed (the route's gateways
/// in order, failing over only when the provider certainly holds nothing), picker (options then
/// execute) and two-step collection all start attempts of one intent; the first paid attempt
/// pays the intent and a later paid one is flagged for review.
/// </summary>
public static class IntentFlows
{
    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    private static string Fingerprint(CheckoutRequest request) =>
        Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes($"intent|{request.Amount.Minor}|{request.Amount.Currency}")));

    /// <summary>Whether a failure proves the provider holds nothing (routing may move on).</summary>
    public static bool AllowsFailover(Exception error) => error is EgypayException { AllowsFailover: true };

    private static string MethodKind(PaymentMethod? method) => method is null ? "default" : method.Type;

    /// <summary>The started payment with its intent (and the gateways passed over).</summary>
    internal static StartedPayment WithIntent(StartedPayment s, PaymentIntent? intent, IReadOnlyList<SkippedGateway>? skipped = null) =>
        new(s.Payment, s.Checkout, s.Replayed, intent?.Id ?? s.IntentId) { Intent = intent, Skipped = skipped ?? s.Skipped };

    internal static async Task<PaymentIntent> OpenIntentAsync(PaymentService p, Ctx ctx, string owner, CheckoutRequest request)
    {
        request.Validate();
        var sctx = p.In(ctx, owner);
        var fingerprint = Fingerprint(request);
        if (request.IdempotencyKey is { } key)
        {
            if (await IntentStore.FindIntentByKeyAsync(sctx, owner, key) is { } existing)
            {
                if (existing.Fingerprint is null || existing.Fingerprint != fingerprint)
                {
                    throw Errors.IdempotencyConflict(key);
                }
                return existing;
            }
        }
        var beneficiary = "";
        if (request.OnBehalfOf is { } behalf)
        {
            if (owner != Owners.Central || behalf.Length == 0)
            {
                throw Errors.InvalidRequest("only the central application collects on behalf of a tenant");
            }
            if (p.Manager.Tenancy is { } tenants)
            {
                TenantRecord? found;
                try
                {
                    found = await tenants.TenantAsync(ctx, behalf);
                }
                catch (Exception error) when (error is not EgypayException)
                {
                    throw Errors.Framework(error.Message, error);
                }
                if (found is null)
                {
                    throw Errors.NotFound($"tenant `{behalf}`");
                }
            }
            beneficiary = behalf;
        }
        var template = request.Clone();
        template.Reference = "";
        template.IdempotencyKey = null;
        var intent = await IntentStore.InsertIntentAsync(sctx, new NewIntent
        {
            TenantId = owner,
            Reference = References.NewIntent(),
            IdempotencyKey = request.IdempotencyKey,
            Fingerprint = fingerprint,
            Amount = request.Amount,
            Description = request.Description,
            Customer = request.Customer.ToJson(),
            Items = Json.Array(request.Items.Select(i => (JsonNode?)i.ToJson())),
            Metadata = (JsonObject)request.Metadata.DeepClone(),
            Template = template.ToJson(),
            BeneficiaryId = beneficiary,
        });
        if (intent is not null)
        {
            return intent;
        }
        // Lost a race on the idempotency key.
        var raceKey = request.IdempotencyKey ?? "";
        return await IntentStore.FindIntentByKeyAsync(sctx, owner, raceKey) ?? throw Errors.IdempotencyConflict(raceKey);
    }

    internal static Task<PaymentIntent?> FindScopeIntentAsync(PaymentService p, string reference, Ctx ctx)
    {
        var owner = p.Owner(ctx);
        return IntentStore.FindIntentAsync(p.In(ctx, owner), owner, reference);
    }

    /// <summary>The intent with reference (<c>not_found</c> when there is none).</summary>
    internal static async Task<PaymentIntent> IntentOrFailAsync(PaymentService p, Ctx ctx, string reference) =>
        await FindScopeIntentAsync(p, reference, ctx) ?? throw Errors.NotFound($"payment intent `{reference}`");

    internal static async Task<PaymentIntent> CancelAsync(PaymentService p, string reference, Ctx ctx)
    {
        var intent = await IntentOrFailAsync(p, ctx, reference);
        var sctx = p.In(ctx, p.Owner(ctx));
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            var current = await IntentStore.LockIntentAsync(sctx, intent.Id);
            if (current.Status == "paid")
            {
                throw Errors.InvalidState(current.Reference, "paid", "cancelled");
            }
            await IntentStore.UpdateIntentAsync(sctx, intent.Id, new Values { ["status"] = "cancelled" });
        });
        return await IntentOrFailAsync(p, ctx, reference);
    }

    /// <summary>The checkout request every attempt of intent starts from: a new reference, no idempotency key, the intent's amount.</summary>
    internal static CheckoutRequest Template(PaymentIntent intent)
    {
        CheckoutRequest request;
        try
        {
            request = CheckoutRequest.FromJson(Json.Decode(intent.Template));
        }
        catch (Exception error) when (error is FormatException or System.Text.Json.JsonException or EgypayException or InvalidOperationException)
        {
            throw Errors.Config($"intent {intent.Reference}: {error.Message}");
        }
        request.Reference = References.NewPayment();
        request.IdempotencyKey = null;
        request.Amount = intent.Amount;
        return request;
    }

    /// <summary>Refuse an intent that is not open.</summary>
    internal static void RequireOpen(PaymentIntent intent)
    {
        if (!intent.IsOpen)
        {
            throw Errors.InvalidState(intent.Reference, intent.Status, "paid again");
        }
    }

    /// <summary>
    /// An attempt of intent that is still open and can be shown again (same gateway and method, a
    /// page or code the customer can still use). gateway null and method null match any.
    /// </summary>
    internal static async Task<StartedPayment?> ReusableAttemptAsync(PaymentService p, Ctx ctx, string owner, PaymentIntent intent, string? gateway, string? method)
    {
        var list = await IntentStore.IntentAttemptsAsync(p.In(ctx, owner), intent.Id);
        static bool Open(PaymentTransaction a) => a.Status is PaymentStatus.Pending or PaymentStatus.RequiresAction;
        // An attempt still open without a page or code is being created, or its outcome is unknown
        // (a timeout): the provider may hold a payment, so no other attempt starts until
        // reconciliation settles it.
        foreach (var a in list)
        {
            if (Open(a) && a.Action is null)
            {
                var status = a.LastError is not null ? "awaiting the provider's confirmation" : "being created";
                throw Errors.InvalidState(a.Reference, status, "followed by another attempt of " + intent.Reference);
            }
        }
        for (var i = list.Count - 1; i >= 0; i--)
        {
            var a = list[i];
            if (!Open(a) || a.Action is not { } action)
            {
                continue;
            }
            if (gateway is not null && a.Provider != gateway)
            {
                continue;
            }
            if (method is not null && MethodKind(a.Method) != method)
            {
                continue;
            }
            return WithIntent(StartedPayment.From(a, action, true), intent);
        }
        return null;
    }

    internal static async Task<StartedPayment> RoutedCheckoutAsync(PaymentService p, Ctx ctx, CheckoutRequest request, Route? route, RoutingContext? routingContext)
    {
        var owner = p.Owner(ctx);
        var intent = await OpenIntentAsync(p, ctx, owner, request);
        RequireOpen(intent);
        if (await ReusableAttemptAsync(p, ctx, owner, intent, null, null) is { } reused)
        {
            return reused;
        }
        // An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
        if (route is null || route.IsEmpty)
        {
            if (await RoutedFlows.CheckoutByRulesAsync(p, ctx, owner, intent, request, routingContext) is { } byRules)
            {
                return byRules;
            }
        }
        var chosen = route is { IsEmpty: false } ? route : await SettingsRouteAsync(p, ctx, owner);
        var template = Template(intent);
        template.Methods = [.. request.Methods];
        var skipped = new List<SkippedGateway>();
        Exception? lastError = null;
        foreach (var name in chosen.Gateways)
        {
            var attempt = template.Clone();
            attempt.Reference = References.NewPayment();
            var reference = attempt.Reference;
            StartedPayment started;
            try
            {
                started = await p.StartAttemptAsync(ctx, owner, name, attempt, intent.Id, null, null);
            }
            catch (Exception error) when (AllowsFailover(error))
            {
                p.Manager.Log.Warn("egypay routed past a gateway", Attrs(("gateway", name), ("error", error.Message)));
                skipped.Add(await SkippedGatewayAsync(p, ctx, owner, name, reference, error));
                lastError = error;
                continue;
            }
            return WithIntent(started, intent, skipped);
        }
        throw lastError ?? Errors.Unavailable("route", "the route names no gateway");
    }

    /// <summary>The gateway a routed checkout passed over (with its attempt's reference when one was stored).</summary>
    internal static async Task<SkippedGateway> SkippedGatewayAsync(PaymentService p, Ctx ctx, string owner, string name, string reference, Exception cause)
    {
        var stored = await PaymentStore.FindAsync(p.In(ctx, owner), owner, reference);
        return new SkippedGateway(name, cause.Message, stored is not null ? reference : null);
    }

    /// <summary>The owner's route setting, else EGYPAY_ROUTE, else the default gateway.</summary>
    internal static async Task<Route> SettingsRouteAsync(PaymentService p, Ctx ctx, string owner)
    {
        if (await p.Manager.OwnerRouteOrderAsync(ctx, owner) is { } order)
        {
            return order;
        }
        var config = p.Manager.Config;
        return config.Routing.Route.Count == 0 ? Route.Of(config.Default) : Route.Of([.. config.Routing.Route]);
    }

    /// <summary>The gateway order of the owner (route then every configured gateway, ordinal-sorted).</summary>
    internal static async Task<List<string>> SettingsRouteNamesAsync(PaymentService p, Ctx ctx, string owner)
    {
        var config = p.Manager.Config;
        List<string> names;
        if (await p.Manager.OwnerRouteOrderAsync(ctx, owner) is { } order)
        {
            names = [.. order.Gateways];
        }
        else
        {
            names = [.. config.Routing.Route];
        }
        return names;
    }

    internal static List<string> WithConfigured(EgypayConfig config, List<string> names)
    {
        var all = new List<string>(names);
        foreach (var name in config.Drivers.Keys.Order(StringComparer.Ordinal))
        {
            if (!all.Contains(name))
            {
                all.Add(name);
            }
        }
        return all;
    }

    private static EgypayException? Check(Action fn)
    {
        try
        {
            fn();
            return null;
        }
        catch (EgypayException error)
        {
            return error;
        }
    }

    /// <summary>a + b, saturating at the int64 bounds.</summary>
    internal static long SaturatingAdd(long a, long b)
    {
        var sum = (Int128)a + b;
        return sum > long.MaxValue ? long.MaxValue : sum < long.MinValue ? long.MinValue : (long)sum;
    }

    internal static async Task<List<GatewayOption>> OptionsAsync(PaymentService p, string reference, Ctx ctx)
    {
        var intent = await IntentOrFailAsync(p, ctx, reference);
        var owner = p.Owner(ctx);
        if (await RoutedFlows.OptionsByRulesAsync(p, ctx, owner, intent) is { } byRules)
        {
            return byRules;
        }
        var config = p.Manager.Config;
        var names = WithConfigured(config, await SettingsRouteNamesAsync(p, ctx, owner));
        var schedule = p.Manager.Fees;
        var list = new List<GatewayOption>();
        foreach (var name in names)
        {
            Driver driver;
            try
            {
                driver = await p.DriverForAsync(owner, name, ctx);
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                continue;
            }
            var dc = driver.Config;
            // A gateway without this owner's credentials isn't an option at all.
            if (driver.Gateway.ConfigKeys.Missing(dc).Count > 0)
            {
                continue;
            }
            var allowed = dc.Methods ?? [];
            bool IsAllowed(string kind) => allowed.Count == 0 || allowed.Contains(kind);
            // A provider that lists its own methods (with its own customer charges) for this amount
            // is asked; when it can't answer, the static method list stands.
            var closed = await driver.CircuitClosedAsync(ctx);
            IReadOnlyList<ProviderMethod> listed = [];
            if (closed)
            {
                try
                {
                    listed = await driver.Gateway.ProviderMethodsAsync(ctx, dc, intent.Amount);
                }
                catch (Exception error) when (error is not OperationCanceledException)
                {
                    p.Manager.Log.Warn("egypay provider method list failed", Attrs(("gateway", name), ("error", error.Message)));
                    listed = [];
                }
            }
            var rows = new List<(string Method, ProviderMethod? Listed)>();
            if (listed.Count == 0)
            {
                rows.AddRange(driver.Capabilities.Methods.Where(IsAllowed).Select(m => (m, (ProviderMethod?)null)));
            }
            else
            {
                rows.AddRange(listed.Where(l => IsAllowed(l.Method.Type)).Select(l => (l.Method.Type, (ProviderMethod?)l)));
            }
            var currency = intent.Amount.Currency;
            foreach (var (method, provided) in rows)
            {
                var surcharge = schedule.SurchargeFor(name, intent.Amount, method);
                var total = new Money(SaturatingAdd(intent.Amount.Minor, surcharge.Minor), currency);
                var problem = Check(() => driver.CheckAvailability(total, [method], true));
                if (problem is null && !closed)
                {
                    problem = Errors.CircuitOpen(name);
                }
                var open = intent.IsOpen;
                var option = new GatewayOption
                {
                    Gateway = name,
                    Driver = dc.Driver,
                    Label = dc.Label,
                    Logo = dc.Logo,
                    Method = method,
                    Total = total,
                    Surcharge = surcharge,
                    Fees = schedule.Quote(name, total, method, false),
                    Min = dc.MinMinor is { } min ? new Money(min, currency) : null,
                    Max = dc.MaxMinor is { } max ? new Money(max, currency) : null,
                    Available = problem is null && open,
                    Reason = problem is not null ? problem.Message : !open ? "the intent is " + intent.Status : null,
                };
                if (provided is not null)
                {
                    option.ProviderMethod = provided.Method;
                    option.ProviderLabel = provided.Label;
                    if (provided.Total.Currency == currency)
                    {
                        var charge = provided.Total.Minor - intent.Amount.Minor;
                        option.ProviderCharge = new Money(charge > 0 ? charge : 0, currency);
                    }
                }
                list.Add(option);
            }
        }
        return list;
    }

    internal static async Task<StartedPayment> ExecuteAsync(PaymentService p, string reference, Selection selection, Ctx ctx)
    {
        var intent = await IntentOrFailAsync(p, ctx, reference);
        RequireOpen(intent);
        var owner = p.Owner(ctx);
        var kind = MethodKind(selection.Method);
        if (await ReusableAttemptAsync(p, ctx, owner, intent, selection.Gateway, kind) is { } reused)
        {
            return reused;
        }
        var request = Template(intent);
        if (selection.Method is { } chosenMethod)
        {
            request.Methods = [chosenMethod];
        }
        foreach (var (k, v) in selection.Options)
        {
            request.Options[k] = v?.DeepClone();
        }
        var chosen = selection.Method?.Type ?? "";
        if (await RoutedFlows.ExecuteByRulesAsync(p, ctx, owner, intent, request.Clone(), selection.Gateway, chosen) is { } byRules)
        {
            return byRules;
        }
        var extra = p.Manager.Fees.SurchargeFor(selection.Gateway, intent.Amount, chosen);
        if (extra.Minor > 0)
        {
            request.Amount = new Money(SaturatingAdd(intent.Amount.Minor, extra.Minor), intent.Amount.Currency);
            request.Metadata["egypay_surcharge_minor"] = extra.Minor;
        }
        var started = await p.StartAttemptAsync(ctx, owner, selection.Gateway, request, intent.Id, null, null);
        return WithIntent(started, intent);
    }

    /// <summary>
    /// Whether an attempt may ask its provider to complete: not when another attempt of its intent
    /// already won, or another live attempt claimed a completion. Call it inside the transaction
    /// that claims.
    /// </summary>
    public static async Task<bool> AllowsCompletionAsync(Ctx ctx, PaymentTransaction payment)
    {
        if (payment.IntentId is not { } intentId)
        {
            return true;
        }
        // The payment's row first, then the intent's: the order a status report takes them in, so
        // a completion claim and a settlement of the same attempt never wait on each other.
        await PaymentStore.LockAsync(ctx, payment.Id);
        var intent = await IntentStore.LockIntentAsync(ctx, intentId);
        if (intent.PaidTransactionId is { } paid && paid != payment.Id)
        {
            return false;
        }
        foreach (var other in await IntentStore.IntentAttemptsAsync(ctx, intentId))
        {
            if (other.Id != payment.Id && other.CompletionRequestedAt is not null &&
                other.Status is not (PaymentStatus.Failed or PaymentStatus.Expired or PaymentStatus.Cancelled))
            {
                return false;
            }
        }
        return true;
    }

    private static string? PlannedCountry(string decision)
    {
        if (!Json.TryDecode(decision, out var plan) || plan is not JsonObject o || !Json.IsTrue(o["country_sensitive"]))
        {
            return null;
        }
        return o["country"] is JsonObject country ? Json.AsString(country["value"]) : null;
    }

    /// <summary>
    /// The review reason of a status report for an attempt of an intent: a payer from another
    /// country than the one the route was chosen for, and a second paid attempt (the first paid
    /// attempt pays the intent). Runs under the payment's row lock.
    /// </summary>
    public static async Task<string> ReviewAsync(Ctx ctx, PaymentTransaction current, Update u, bool transition, PaymentStatus target, string review)
    {
        if (current.IntentId is not { } intentId)
        {
            return review;
        }
        void Join(string reason) => review = review.Length == 0 ? reason : review + "; " + reason;
        var reported = u.PayerCountry is null ? "" : StatusMachine.NormalizeCountry(u.PayerCountry);
        var paidFrom = "";
        if (transition && target == PaymentStatus.Paid)
        {
            paidFrom = reported;
            if (paidFrom.Length == 0 && current.PayerCountry is not null)
            {
                paidFrom = current.PayerCountry;
            }
        }
        else if (!transition && current.Status.IsPaid() && current.PayerCountry is null)
        {
            paidFrom = reported;
        }
        if (paidFrom.Length > 0)
        {
            var intent = await IntentStore.FindIntentIdAsync(ctx, intentId);
            if (intent?.RoutingDecision is { } decision && PlannedCountry(decision) is { } routed && routed != paidFrom)
            {
                Join($"country_mismatch: routed {routed}, card {paidFrom}");
            }
        }
        if (transition && target == PaymentStatus.Paid)
        {
            var intent = await IntentStore.LockIntentAsync(ctx, intentId);
            var won = intent.PaidTransactionId is { } paid ? paid == current.Id : await IntentStore.ClaimIntentPaidAsync(ctx, intent.Id, current.Id);
            if (!won)
            {
                Join($"intent {intent.Reference} was already paid by another attempt: the customer paid twice");
            }
        }
        return review;
    }

    /// <summary>Copy the routing columns (and the intent) onto a new transaction; null columns add only the intent.</summary>
    public static void FillRouted(object? routed, NewTransaction transaction, long? intentId)
    {
        if (intentId is { } id)
        {
            transaction.IntentId = id;
        }
        if (routed is not RoutedColumns c)
        {
            return;
        }
        transaction.BaseAmount = c.BaseAmount;
        transaction.FxQuoteId = c.FxQuoteId;
        transaction.RoutingRule = c.RoutingRule;
    }

    internal static async Task<PaymentRefund> RefundInBaseAsync(PaymentService p, string reference, Money baseAmount, RefundRequest request, Ctx ctx)
    {
        var payment = await p.FindOrFailAsync(reference, ctx);
        if (payment.BaseAmount is not { } paymentBase)
        {
            return await p.RefundAsync(reference, request with { Amount = baseAmount }, ctx);
        }
        var sctx = p.In(ctx, payment.TenantId);
        var refunds = await PaymentStore.RefundsOfAsync(sctx, payment.Id);
        long baseBefore = 0;
        long presentmentBefore = 0;
        foreach (var refund in refunds)
        {
            if (refund.Status == "failed" || refund.RefundReference == request.RefundReference)
            {
                continue;
            }
            if (refund.BaseAmountMinor is { } b)
            {
                baseBefore += b;
            }
            presentmentBefore += refund.AmountMinor;
        }
        Money amount;
        try
        {
            amount = Conversion.RefundShare(paymentBase, payment.Amount, baseAmount,
                new Money(baseBefore, paymentBase.Currency), new Money(presentmentBefore, payment.Amount.Currency));
        }
        catch (FxException error)
        {
            throw error.ToGatewayError();
        }
        var made = await p.RefundAsync(reference, request with { Amount = amount }, ctx);
        await IntentStore.SetRefundBaseAsync(sctx, made.Id, baseAmount.Minor);
        return made with { BaseAmountMinor = baseAmount.Minor };
    }
}
