using System.Globalization;
using Egypay.Db;
using Egypay.Gateway;

namespace Egypay;

/// <summary>
/// A gateway with one owner's resolved config. Every provider call goes through it: it refuses
/// to call a provider inside a database transaction and keeps the circuit breaker.
/// </summary>
public sealed class Driver(IGateway gateway, DriverConfig config, string owner, Egypay.Circuit.Breaker? breaker, IKeyStore keys)
{
    /// <summary>The driver implementation.</summary>
    public IGateway Gateway { get; } = gateway;

    /// <summary>The resolved config.</summary>
    public DriverConfig Config { get; } = config;

    /// <summary>The owner whose credentials the config holds ('' for central).</summary>
    public string Owner { get; } = owner;

    /// <summary>The gateway's name.</summary>
    public string Name => Config.Name;

    /// <summary>The driver's capabilities.</summary>
    public Capabilities Capabilities => Gateway.Capabilities;

    /// <summary>The same driver with another config.</summary>
    public Driver WithConfig(DriverConfig other) => new(Gateway, other, Owner, breaker, keys);

    /// <summary>Whether the gateway's circuit lets calls through.</summary>
    public async Task<bool> CircuitClosedAsync(Ctx ctx) => breaker is null || await breaker.IsClosedAsync(ctx, Owner, Name);

    private async Task RecordAsync(Ctx ctx, Exception? error)
    {
        if (breaker is not null)
        {
            await breaker.RecordAsync(ctx, Owner, Name, error);
        }
    }

    /// <summary>
    /// Refuse provider calls inside a database transaction: a slow provider would hold the
    /// transaction's locks, and a rolled back transaction would forget what the provider did.
    /// </summary>
    public void Outside()
    {
        if (TransactionContext.InTransaction)
        {
            throw Errors.Framework($"egypay refused to call provider `{Name}` inside a database transaction");
        }
    }

    private async Task<T> RecordedAsync<T>(Ctx ctx, Func<Task<T>> call)
    {
        T result;
        try
        {
            result = await call();
        }
        catch (Exception error)
        {
            await RecordAsync(ctx, error);
            throw;
        }
        await RecordAsync(ctx, null);
        return result;
    }

    /// <summary>Start a payment with the provider.</summary>
    public async Task<Checkout> CheckoutAsync(Ctx ctx, CheckoutRequest request)
    {
        request.Validate();
        Outside();
        if (!await CircuitClosedAsync(ctx))
        {
            throw Errors.CircuitOpen(Name);
        }
        return await RecordedAsync(ctx, () => Gateway.CheckoutAsync(ctx, Config, request));
    }

    /// <summary>Charge a saved card.</summary>
    public async Task<Checkout> ChargeSavedAsync(Ctx ctx, CheckoutRequest request, CardToken card)
    {
        request.Validate();
        Outside();
        if (!await CircuitClosedAsync(ctx))
        {
            throw Errors.CircuitOpen(Name);
        }
        return await RecordedAsync(ctx, () => Gateway.ChargeSavedAsync(ctx, Config, request, card));
    }

    /// <summary>Ask the provider to complete a payment that needs it.</summary>
    public Task<Inquiry> CompleteAsync(Ctx ctx, PaymentRef payment)
    {
        Outside();
        return Gateway.CompleteAsync(ctx, Config, payment);
    }

    /// <summary>Ask the provider for a payment's state.</summary>
    public Task<Inquiry> InquireAsync(Ctx ctx, PaymentRef payment)
    {
        Outside();
        return RecordedAsync(ctx, () => Gateway.InquireAsync(ctx, Config, payment));
    }

    /// <summary>Refund (part of) a payment.</summary>
    public Task<OperationResult> RefundAsync(Ctx ctx, PaymentRef payment, RefundRequest request)
    {
        if (request.Amount.Minor <= 0 || request.Amount.Currency != payment.Amount.Currency)
        {
            throw Errors.InvalidRequest($"cannot refund {request.Amount} of a {payment.Amount} payment");
        }
        Outside();
        return Gateway.RefundAsync(ctx, Config, payment, request);
    }

    /// <summary>Void a payment.</summary>
    public Task<OperationResult> VoidAsync(Ctx ctx, PaymentRef payment)
    {
        Outside();
        return Gateway.VoidAsync(ctx, Config, payment);
    }

    /// <summary>Capture an authorized payment.</summary>
    public Task<OperationResult> CaptureAsync(Ctx ctx, PaymentRef payment, Money amount)
    {
        Outside();
        return Gateway.CaptureAsync(ctx, Config, payment, amount);
    }

    /// <summary>Cancel an open payment.</summary>
    public Task<OperationResult> CancelAsync(Ctx ctx, PaymentRef payment)
    {
        Outside();
        return Gateway.CancelAsync(ctx, Config, payment);
    }

    /// <summary>Verify a webhook's signature and parse it.</summary>
    public Task<WebhookEvent> VerifyWebhookAsync(Ctx ctx, IncomingRequest request) => Gateway.VerifyWebhookAsync(ctx, Config, request, keys);

    /// <summary>Whether the request looks like this provider's webhook.</summary>
    public bool ClaimsWebhook(IncomingRequest request) => Gateway.ClaimsWebhook(request);

    /// <summary>
    /// The replay window in seconds: the gateway's webhook_tolerance option, else global when
    /// set, else the driver's own.
    /// </summary>
    public long WebhookTolerance(long global)
    {
        var v = Config.Get("webhook_tolerance");
        if (v is { Length: > 0 } && v.All(char.IsAsciiDigit) && long.TryParse(v, NumberStyles.None, CultureInfo.InvariantCulture, out var n))
        {
            return n;
        }
        return global > 0 ? global : Gateway.WebhookTolerance;
    }

    /// <summary>Verify a return redirect.</summary>
    public Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, IncomingRequest request) => Gateway.VerifyReturnAsync(ctx, Config, request);

    /// <summary>What the provider expects back from a webhook.</summary>
    public WebhookAck WebhookAck => Gateway.WebhookAck;

    /// <summary>
    /// Check that a gateway may take a checkout: enabled, configured, offering the methods,
    /// taking the currency, within its limits.
    /// </summary>
    public void CheckAvailability(Money amount, IEnumerable<string> methods, bool checkLimits)
    {
        EgypayException Unavailable(string reason) => Errors.Unavailable(Name, reason);
        if (!Config.IsEnabled)
        {
            throw Unavailable("disabled");
        }
        var missing = Gateway.ConfigKeys.Missing(Config);
        if (missing.Count > 0)
        {
            throw Errors.NotConfigured(Name, string.Join(", ", missing));
        }
        var caps = Capabilities;
        var allowed = Config.Methods ?? [];
        foreach (var method in methods)
        {
            if (method == "other")
            {
                continue;
            }
            if (caps.Methods.Count > 0 && !caps.Methods.Contains(method))
            {
                throw Unavailable("does not offer " + method);
            }
            if (allowed.Count > 0 && !allowed.Contains(method))
            {
                throw Unavailable(method + " is not enabled");
            }
        }
        var code = amount.Currency;
        var currencies = Config.Currencies ?? [];
        if (currencies.Count > 0 && !currencies.Contains(code))
        {
            throw Unavailable("does not take " + code);
        }
        if (caps.Currencies.Currencies is { } supported && !supported.Contains(code))
        {
            throw Unavailable("does not take " + code);
        }
        if (caps.Currencies.Minimums.TryGetValue(code, out var providerMin) && amount.Minor < providerMin)
        {
            throw Unavailable("below the provider's minimum of " + new Money(providerMin, code).Decimal);
        }
        if (!checkLimits)
        {
            return;
        }
        if (Config.MinMinor is { } min && amount.Minor < min)
        {
            throw Unavailable("below the minimum of " + new Money(min, code).Decimal);
        }
        if (Config.MaxMinor is { } max && amount.Minor > max)
        {
            throw Unavailable("above the maximum of " + new Money(max, code).Decimal);
        }
    }
}
