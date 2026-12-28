using System.Text.Json.Nodes;
using Egypay.Fx;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Routing;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Intents;

/// <summary>What a rules-routed attempt records besides a plain one.</summary>
public sealed record RoutedColumns(Money? BaseAmount, long? FxQuoteId, string? RoutingRule);

/// <summary>
/// Routing with rules: the decision taken for an intent, the exchange rates locked for it, and the
/// attempts it starts. With no routing rules anywhere nothing here runs and routing is exactly
/// 0.2's. With rules, an intent's plan is taken once, stored on the intent and reused; the facts
/// of the moment (circuits, credentials, rates) are applied again each time. Rates are locked per
/// intent and currency for EGYPAY_FX_QUOTE_TTL seconds.
/// </summary>
public static class RoutedFlows
{
    private sealed record LockedQuote(string Currency, long Id, string Reference);

    private sealed record IntentRouting(Plan Plan, Decision Decision, List<LockedQuote> Quotes);

    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    private static RoutedColumns Columns(IntentRouting r, PaymentIntent intent, Candidate candidate)
    {
        if (candidate.Currency == intent.Amount.Currency)
        {
            return new RoutedColumns(null, null, r.Decision.RouteRule);
        }
        var quote = r.Quotes.FirstOrDefault(q => q.Currency == candidate.Currency);
        return new RoutedColumns(intent.Amount, quote?.Id, r.Decision.RouteRule);
    }

    private static ExchangeRate? QuoteRate(Quote q)
    {
        try
        {
            var rate = ExchangeRate.Create(Currencies.Parse(q.BaseCurrency), Currencies.Parse(q.PresentmentCurrency), q.Rate, q.Per);
            return rate with { On = q.RateDate ?? rate.On, Provider = q.RateProvider };
        }
        catch (Exception error) when (error is FxException or EgypayException)
        {
            return null;
        }
    }

    private static long? SpecMinor(MoneySpec? spec, string code)
    {
        if (spec is null || !Ascii.EqualFold(spec.Currency, code))
        {
            return null;
        }
        return Ascii.ParseInt64(spec.Minor);
    }

    /// <summary>A surcharge from the rules for gateway/method ('' = none) on amount (presentment currency).</summary>
    public static long RuleSurcharge(Plan plan, string gateway, string method, Money amount)
    {
        long total = 0;
        var code = amount.Currency;
        foreach (var spec in plan.Surcharge ?? [])
        {
            if ((spec.Gateway is not null && spec.Gateway != gateway) ||
                (spec.Method is not null && (method.Length == 0 || spec.Method != method)) ||
                (spec.Currency is not null && !Ascii.EqualFold(spec.Currency, code)))
            {
                continue;
            }
            long part = 0;
            if (spec.Bps is not null && Ascii.ParseInt64(spec.Bps) is { } bps)
            {
                // Half-up on the basis points, like the fee schedule (Go's wrapping int64 product).
                part = IntentFlows.SaturatingAdd(part, unchecked((amount.Minor * bps) + 5_000) / 10_000);
            }
            if (SpecMinor(spec.Fixed, code) is { } fixedMinor)
            {
                part = IntentFlows.SaturatingAdd(part, fixedMinor);
            }
            if (SpecMinor(spec.Min, code) is { } minimum)
            {
                part = Math.Max(part, minimum);
            }
            if (SpecMinor(spec.Max, code) is { } maximum)
            {
                part = Math.Min(part, maximum);
            }
            total = IntentFlows.SaturatingAdd(total, Math.Max(part, 0));
        }
        return total;
    }

    private static List<string> RequestKinds(CheckoutRequest request) => request.Methods.Select(m => m.Type).ToList();

    private static string ScopeName(string owner) => owner == Owners.Central ? "central" : "tenant";

    /// <summary>A copy of a routing context deep enough to change its amount, scope and methods.</summary>
    internal static RoutingContext Copy(RoutingContext c) => new(c.Amount)
    {
        Methods = [.. c.Methods],
        CountrySignals = c.CountrySignals,
        CountryPrecedence = c.CountryPrecedence is null ? null : [.. c.CountryPrecedence],
        CustomerId = c.CustomerId,
        Groups = [.. c.Groups],
        Returning = c.Returning,
        Scope = c.Scope,
        Tenant = new Dictionary<string, string>(c.Tenant, StringComparer.Ordinal),
        Channel = c.Channel,
        Purpose = c.Purpose,
        OnBehalfOf = c.OnBehalfOf,
        Metadata = new Dictionary<string, string>(c.Metadata, StringComparer.Ordinal),
    };

    /// <summary>The routing rule layers for owner from every source: the central ones, and for a tenant its own.</summary>
    public static async Task<List<RuleLayer>> RuleLayersAsync(PaymentService p, Ctx ctx, string owner)
    {
        var sources = p.Manager.RulesSources();
        List<string> owners = owner == Owners.Central ? [Owners.Central] : [Owners.Central, owner];
        var layers = new List<RuleLayer>();
        foreach (var layerOwner in owners)
        {
            foreach (var source in sources)
            {
                var sctx = source.UsesStorage ? p.In(ctx, layerOwner) : ctx;
                layers.AddRange(await source.RulesAsync(sctx, layerOwner));
            }
        }
        return layers;
    }

    internal static async Task<MergedRules> MergedRulesAsync(PaymentService p, Ctx ctx, string owner)
    {
        var (merged, diagnostics) = RuleMerge.Merge(await RuleLayersAsync(p, ctx, owner));
        foreach (var d in diagnostics)
        {
            p.Manager.Log.Warn("egypay routing rules: " + d.Message, Attrs(("code", d.Code)));
        }
        return merged;
    }

    /// <summary>What every gateway of owner can do now.</summary>
    public static async Task<GatewayFacts> GatewayFactsAsync(PaymentService p, Ctx ctx, string owner)
    {
        var config = p.Manager.Config;
        var facts = new GatewayFacts
        {
            Fx = new FxFacts { Rounding = config.Routing.Fx.Rounding, MarkupBps = config.Routing.Fx.MarkupBps },
        };
        if (await p.Manager.OwnerRouteOrderAsync(ctx, owner) is { } order)
        {
            facts.SettingsRoute = [.. order.Gateways];
        }
        else if (config.Routing.Route.Count == 0)
        {
            facts.SettingsRoute = [config.Default];
        }
        else
        {
            facts.SettingsRoute = [.. config.Routing.Route];
        }
        foreach (var name in IntentFlows.WithConfigured(config, facts.SettingsRoute))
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
            var caps = driver.Capabilities;
            var allowed = dc.Methods ?? [];
            var configured = dc.Currencies ?? [];
            List<string>? currencies;
            var supported = caps.Currencies.Currencies;
            if (supported is null && configured.Count == 0)
            {
                currencies = null;
            }
            else if (supported is null)
            {
                currencies = [.. configured];
            }
            else if (configured.Count == 0)
            {
                currencies = [.. supported];
            }
            else
            {
                currencies = supported.Where(configured.Contains).ToList();
            }
            var limits = new Dictionary<string, Limit>(StringComparer.Ordinal);
            foreach (var (currency, minimum) in caps.Currencies.Minimums)
            {
                limits[currency] = Limit.Of(minimum, null);
            }
            // min_minor/max_minor are in the gateway's own currency (limits_currency, else its
            // single configured currency, else EGP as in 0.2).
            if (dc.MinMinor is not null || dc.MaxMinor is not null)
            {
                var currency = "EGP";
                if (dc.Get("limits_currency") is { Length: > 0 } lc)
                {
                    currency = lc.ToUpperInvariant();
                }
                else if (configured.Count == 1)
                {
                    currency = configured[0];
                }
                var limit = Limit.Of(dc.MinMinor, dc.MaxMinor);
                if (limits.TryGetValue(currency, out var existing))
                {
                    limit = existing.Stricter(limit);
                }
                limits[currency] = limit;
            }
            var fact = new GatewayFact
            {
                Driver = dc.Driver,
                Configured = driver.Gateway.ConfigKeys.Missing(dc).Count == 0,
                Enabled = dc.IsEnabled,
                CircuitOpen = !await driver.CircuitClosedAsync(ctx),
                Methods = caps.Methods.Where(m => allowed.Count == 0 || allowed.Contains(m)).ToList(),
                Currencies = currencies,
                MethodCurrencies = caps.Currencies.MethodCurrencies.ToDictionary(kv => kv.Key, kv => kv.Value.ToList(), StringComparer.Ordinal),
                Limits = limits,
                Granularity = caps.Currencies.Granularity.ToDictionary(kv => kv.Key, kv => Ascii.Text(kv.Value), StringComparer.Ordinal),
                Label = dc.Label,
            };
            if (dc.Get("currency") is { Length: > 0 } defaultCurrency)
            {
                fact.DefaultCurrency = defaultCurrency.ToUpperInvariant();
            }
            facts.Gateways[name] = fact;
        }
        return facts;
    }

    private static Plan ParsePlan(string text) => Plan.FromJson(Json.Decode(text));

    private static string DateOnly(DateTimeOffset at) => at.UtcDateTime.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);

    /// <summary>
    /// The routing of an open intent: its stored plan (taken now when it has none and the scope has
    /// rules), with today's facts and the rates locked for it. Null: no rules, 0.2 routing.
    /// </summary>
    private static async Task<IntentRouting?> RoutingForAsync(
        PaymentService p, Ctx ctx, string owner, PaymentIntent intent, RoutingContext? routingContext, List<string> methods)
    {
        var template = IntentFlows.Template(intent);
        RoutingContext ContextFor()
        {
            var c = routingContext is not null ? Copy(routingContext) : RoutingContext.FromRequest(template);
            c.Amount = intent.Amount;
            return c;
        }
        Plan plan;
        RoutingContext current;
        if (intent.RoutingDecision is { } stored)
        {
            try
            {
                plan = ParsePlan(stored);
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                throw Errors.Config($"intent {intent.Reference} routing: {error.Message}");
            }
            current = ContextFor();
        }
        else
        {
            var rules = await MergedRulesAsync(p, ctx, owner);
            if (rules.IsLegacy)
            {
                return null;
            }
            current = ContextFor();
            current.Scope ??= ScopeName(owner);
            plan = Evaluator.PlanFor(rules, current, ctx.Now());
            plan = await StorePlanAsync(p, ctx, owner, intent, plan);
        }
        if (plan.Legacy)
        {
            return null;
        }
        if (methods.Count > 0)
        {
            current.Methods = [.. methods];
        }
        var facts = await GatewayFactsAsync(p, ctx, owner);
        var quotes = await LockRatesAsync(p, ctx, owner, intent, plan, facts);
        var decision = Evaluator.Refilter(plan, current, facts);
        foreach (var candidate in decision.Candidates.Concat(decision.Dropped))
        {
            if (candidate.Rate is null)
            {
                continue;
            }
            if (quotes.FirstOrDefault(q => q.Currency == candidate.Currency) is { } q)
            {
                candidate.Quote = q.Reference;
            }
        }
        return new IntentRouting(plan, decision, quotes);
    }

    /// <summary>Store plan on the intent unless another request stored one first (that one wins).</summary>
    private static async Task<Plan> StorePlanAsync(PaymentService p, Ctx ctx, string owner, PaymentIntent intent, Plan plan)
    {
        var text = Json.Encode(plan.ToJson(), sortKeys: false);
        var contextText = Json.Encode(plan.Context);
        var stored = await IntentStore.StorePlanAsync(p.In(ctx, owner), intent.Id, text, plan.RulesHash, plan.Country.Value, contextText);
        if (stored?.RoutingDecision is not { } decision)
        {
            return plan;
        }
        try
        {
            return ParsePlan(decision);
        }
        catch (Exception error) when (error is not OperationCanceledException)
        {
            throw Errors.Config($"intent routing: {error.Message}");
        }
    }

    private static List<string> WantedCurrencies(Plan plan, GatewayFacts facts)
    {
        var wanted = plan.FixedCurrencies();
        if (plan.Country.Value is { } country && facts.LocalCurrency(country) is { } local && !wanted.Contains(local))
        {
            wanted.Add(local);
            wanted.Sort(StringComparer.Ordinal);
        }
        return wanted;
    }

    /// <summary>Lock (or reuse) a rate from the intent's currency to every currency the plan may present in, and put them in facts.</summary>
    private static async Task<List<LockedQuote>> LockRatesAsync(PaymentService p, Ctx ctx, string owner, PaymentIntent intent, Plan plan, GatewayFacts facts)
    {
        var baseCurrency = intent.Amount.Currency;
        var wanted = WantedCurrencies(plan, facts).Where(c => c != baseCurrency).ToList();
        var list = new List<LockedQuote>();
        if (wanted.Count == 0)
        {
            return list;
        }
        var rates = p.Manager.Rates;
        var settings = p.Manager.Config.Routing.Fx;
        var sctx = p.In(ctx, owner);
        var at = ctx.Now();
        var today = DateOnly(at);
        foreach (var currency in wanted)
        {
            string to;
            try
            {
                to = Currencies.Parse(currency);
            }
            catch (EgypayException)
            {
                continue;
            }
            var latest = await IntentStore.LatestQuoteAsync(sctx, owner, intent.Id, currency);
            if (latest is not null && latest.ExpiresAt > at && QuoteRate(latest) is { } kept)
            {
                facts.Rates.Add(kept);
                list.Add(new LockedQuote(currency, latest.Id, latest.Reference));
                continue;
            }
            if (await rates.RateAsync(ctx, baseCurrency, to, today) is not { } rate)
            {
                continue;
            }
            // A concurrent request may insert the same generation first: its quote wins.
            var quote = await IntentStore.InsertQuoteAsync(sctx, new Quote
            {
                TenantId = owner,
                Reference = "fxq_" + References.RandomToken(24),
                IntentId = intent.Id,
                Generation = latest is not null ? latest.Generation + 1 : 1,
                BaseMinor = intent.Amount.Minor,
                BaseCurrency = baseCurrency,
                PresentmentCurrency = currency,
                Rate = rate.Rate,
                Per = rate.Per,
                RateDate = rate.On,
                RateProvider = rate.Provider,
                Rounding = settings.Rounding.Wire(),
                MarkupBps = plan.MarkupBps ?? settings.MarkupBps,
                ExpiresAt = at.AddSeconds(Math.Max(settings.QuoteTtlSeconds, 60)),
            });
            if (quote is not null && QuoteRate(quote) is { } storedRate)
            {
                facts.Rates.Add(storedRate);
                list.Add(new LockedQuote(currency, quote.Id, quote.Reference));
            }
        }
        return list;
    }

    internal static async Task<Decision?> DecisionAsync(PaymentService p, string reference, Ctx ctx)
    {
        var intent = await IntentFlows.IntentOrFailAsync(p, ctx, reference);
        return (await RoutingForAsync(p, ctx, p.Owner(ctx), intent, null, []))?.Decision;
    }

    internal static async Task<Decision?> RefreshDecisionAsync(PaymentService p, string reference, RoutingContext? routingContext, Ctx ctx)
    {
        var intent = await IntentFlows.IntentOrFailAsync(p, ctx, reference);
        IntentFlows.RequireOpen(intent);
        var owner = p.Owner(ctx);
        // An attempt without a page (being created, or timed out) blocks any change.
        await IntentFlows.ReusableAttemptAsync(p, ctx, owner, intent, "", null);
        await IntentStore.UpdateIntentAsync(p.In(ctx, owner), intent.Id, new Values { ["routing_decision"] = null, ["rules_hash"] = null });
        intent = await IntentFlows.IntentOrFailAsync(p, ctx, reference);
        return (await RoutingForAsync(p, ctx, owner, intent, routingContext, []))?.Decision;
    }

    internal static async Task<Decision> SimulateAsync(PaymentService p, RoutingContext routingContext, Ctx ctx)
    {
        var owner = p.Owner(ctx);
        var rules = await MergedRulesAsync(p, ctx, owner);
        var c = Copy(routingContext);
        c.Scope ??= ScopeName(owner);
        var plan = Evaluator.PlanFor(rules, c, ctx.Now(), new EvaluateOptions { Verbose = true });
        var facts = await GatewayFactsAsync(p, ctx, owner);
        var rates = p.Manager.Rates;
        var today = DateOnly(ctx.Now());
        foreach (var currency in WantedCurrencies(plan, facts))
        {
            string to;
            try
            {
                to = Currencies.Parse(currency);
            }
            catch (EgypayException)
            {
                continue;
            }
            if (to == c.Amount.Currency)
            {
                continue;
            }
            if (await rates.RateAsync(ctx, c.Amount.Currency, to, today) is { } rate)
            {
                facts.Rates.Add(rate);
            }
        }
        return Evaluator.Refilter(plan, c, facts);
    }

    private static async Task<PaymentIntent> ReloadIntentAsync(PaymentService p, Ctx ctx, string owner, PaymentIntent intent) =>
        await IntentStore.FindIntentIdAsync(p.In(ctx, owner), intent.Id) ?? intent;

    /// <summary>The rules path of a routed checkout; null when the scope has no rules.</summary>
    internal static async Task<StartedPayment?> CheckoutByRulesAsync(
        PaymentService p, Ctx ctx, string owner, PaymentIntent intent, CheckoutRequest request, RoutingContext? routingContext)
    {
        if (await RoutingForAsync(p, ctx, owner, intent, routingContext, RequestKinds(request)) is not { } r)
        {
            return null;
        }
        var template = IntentFlows.Template(intent);
        template.Methods = [.. request.Methods];
        var skipped = new List<SkippedGateway>();
        Exception? lastError = null;
        foreach (var candidate in r.Decision.Route())
        {
            var attempt = template.Clone();
            attempt.Reference = References.NewPayment();
            var amount = candidate.Amount ?? intent.Amount;
            var extra = RuleSurcharge(r.Plan, candidate.Gateway, "", amount);
            attempt.Amount = new Money(IntentFlows.SaturatingAdd(amount.Minor, extra), amount.Currency);
            if (extra > 0)
            {
                attempt.Metadata["egypay_surcharge_minor"] = extra;
            }
            if (r.Decision.RouteRule is { } rule)
            {
                attempt.Metadata["egypay_routing_rule"] = rule;
            }
            var reference = attempt.Reference;
            StartedPayment started;
            try
            {
                started = await p.StartAttemptAsync(ctx, owner, candidate.Gateway, attempt, intent.Id, null, Columns(r, intent, candidate));
            }
            catch (Exception error) when (IntentFlows.AllowsFailover(error))
            {
                p.Manager.Log.Warn("egypay routed past a gateway", Attrs(("gateway", candidate.Gateway), ("error", error.Message)));
                skipped.Add(await IntentFlows.SkippedGatewayAsync(p, ctx, owner, candidate.Gateway, reference, error));
                lastError = error;
                continue;
            }
            return IntentFlows.WithIntent(started, await ReloadIntentAsync(p, ctx, owner, intent), skipped);
        }
        throw lastError ?? Errors.NoGateway();
    }

    /// <summary>The rules path of execute: the chosen gateway must be in the decision.</summary>
    internal static async Task<StartedPayment?> ExecuteByRulesAsync(
        PaymentService p, Ctx ctx, string owner, PaymentIntent intent, CheckoutRequest request, string gateway, string method)
    {
        if (await RoutingForAsync(p, ctx, owner, intent, null, method.Length > 0 ? [method] : []) is not { } r)
        {
            return null;
        }
        if (r.Plan.Deny.TryGetValue(gateway, out var denier))
        {
            throw Errors.NotAllowed(gateway, "denied by rule " + denier);
        }
        if (r.Plan.AllowOnly is { } allowOnly && !allowOnly.Contains(gateway))
        {
            throw Errors.NotAllowed(gateway, "not in the rules' allow-list");
        }
        if (r.Decision.Candidate(gateway) is not { } candidate)
        {
            foreach (var dropped in r.Decision.Dropped)
            {
                if (dropped.Gateway == gateway)
                {
                    throw Errors.Unavailable(gateway, dropped.Reason ?? "");
                }
            }
            throw Errors.NotAllowed(gateway, "not offered for this intent");
        }
        var amount = candidate.Amount ?? intent.Amount;
        var extra = IntentFlows.SaturatingAdd(p.Manager.Fees.SurchargeFor(gateway, amount, method).Minor, RuleSurcharge(r.Plan, gateway, method, amount));
        request.Amount = new Money(IntentFlows.SaturatingAdd(amount.Minor, extra), amount.Currency);
        if (extra > 0)
        {
            request.Metadata["egypay_surcharge_minor"] = extra;
        }
        if (r.Decision.RouteRule is { } rule)
        {
            request.Metadata["egypay_routing_rule"] = rule;
        }
        var started = await p.StartAttemptAsync(ctx, owner, gateway, request, intent.Id, null, Columns(r, intent, candidate));
        return IntentFlows.WithIntent(started, await ReloadIntentAsync(p, ctx, owner, intent));
    }

    /// <summary>The picker rows of the rules path; null when the scope has no rules.</summary>
    internal static async Task<List<GatewayOption>?> OptionsByRulesAsync(PaymentService p, Ctx ctx, string owner, PaymentIntent intent)
    {
        if (await RoutingForAsync(p, ctx, owner, intent, null, []) is not { } r)
        {
            return null;
        }
        var schedule = p.Manager.Fees;
        var list = new List<GatewayOption>();
        var open = intent.Status == "open";
        foreach (var candidate in r.Decision.Candidates.Concat(r.Decision.Dropped))
        {
            if (candidate.Reason == "not_configured")
            {
                continue;
            }
            Driver driver;
            try
            {
                driver = await p.DriverForAsync(owner, candidate.Gateway, ctx);
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                continue;
            }
            var config = driver.Config;
            var amount = candidate.Amount ?? intent.Amount;
            IEnumerable<string> methods = candidate.Methods.Count > 0 ? candidate.Methods : driver.Capabilities.Methods;
            foreach (var method in methods.ToList())
            {
                var extra = IntentFlows.SaturatingAdd(schedule.SurchargeFor(candidate.Gateway, amount, method).Minor, RuleSurcharge(r.Plan, candidate.Gateway, method, amount));
                var total = new Money(IntentFlows.SaturatingAdd(amount.Minor, extra), amount.Currency);
                var reason = candidate.Reason;
                if (reason is null && !open)
                {
                    reason = "the intent is " + intent.Status;
                }
                list.Add(new GatewayOption
                {
                    Gateway = candidate.Gateway,
                    Driver = config.Driver,
                    Label = candidate.Label ?? config.Label,
                    Logo = config.Logo,
                    Method = method,
                    Total = total,
                    Surcharge = new Money(extra, amount.Currency),
                    Fees = schedule.Quote(candidate.Gateway, total, method, false),
                    Available = candidate.Available && open,
                    Reason = reason,
                    Role = candidate.Role,
                    Rate = candidate.Rate,
                    BaseAmount = amount.Currency != intent.Amount.Currency ? intent.Amount : null,
                });
            }
        }
        return list;
    }
}
