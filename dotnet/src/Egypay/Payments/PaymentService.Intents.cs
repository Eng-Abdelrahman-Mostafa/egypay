using Egypay.Gateway;
using Egypay.Intents;
using Egypay.Routing;
using Egypay.Store;

namespace Egypay.Payments;

/// <summary>Payment intents, the routed checkout and the gateway picker.</summary>
public sealed partial class PaymentService
{
    /// <summary>Open an intent for request (an idempotency key returns the same intent).</summary>
    public Task<PaymentIntent> CreateIntentAsync(CheckoutRequest request, Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        return IntentFlows.OpenIntentAsync(this, c, Owner(c), request);
    }

    /// <summary>The intent with reference (null when there is none).</summary>
    public Task<PaymentIntent?> IntentAsync(string reference, Ctx? ctx = null) =>
        IntentFlows.FindScopeIntentAsync(this, reference, Manager.Bind(ctx));

    /// <summary>The attempts of the intent with reference, oldest first.</summary>
    public async Task<List<PaymentTransaction>> AttemptsAsync(string reference, Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var intent = await IntentFlows.IntentOrFailAsync(this, c, reference);
        return await IntentStore.IntentAttemptsAsync(In(c, Owner(c)), intent.Id);
    }

    /// <summary>Cancel an open intent (a paid one can't be).</summary>
    public Task<PaymentIntent> CancelIntentAsync(string reference, Ctx? ctx = null) =>
        IntentFlows.CancelAsync(this, reference, Manager.Bind(ctx));

    /// <summary>
    /// Start a payment on the route's gateways in order (null: the owner's rules, else its
    /// settings route, else EGYPAY_ROUTE), moving on only when a gateway certainly holds nothing.
    /// </summary>
    public Task<StartedPayment> CheckoutRoutedAsync(CheckoutRequest request, Route? route = null, Ctx? ctx = null) =>
        IntentFlows.RoutedCheckoutAsync(this, Manager.Bind(ctx), request, route, null);

    /// <summary>A routed checkout with an explicit routing context for the rules (country signals, groups…).</summary>
    public Task<StartedPayment> CheckoutRoutedWithAsync(CheckoutRequest request, RoutingContext routingContext, Ctx? ctx = null) =>
        IntentFlows.RoutedCheckoutAsync(this, Manager.Bind(ctx), request, null, routingContext);

    /// <summary>The gateway × method options the picker offers for an intent.</summary>
    public Task<List<GatewayOption>> OptionsAsync(string reference, Ctx? ctx = null) =>
        IntentFlows.OptionsAsync(this, reference, Manager.Bind(ctx));

    /// <summary>Start (or show again) the attempt the customer chose in the picker.</summary>
    public Task<StartedPayment> ExecuteAsync(string reference, Selection selection, Ctx? ctx = null) =>
        IntentFlows.ExecuteAsync(this, reference, selection, Manager.Bind(ctx));

    /// <summary>The routing decision of an intent (null: no rules, 0.2 routing).</summary>
    public Task<Decision?> DecisionAsync(string reference, Ctx? ctx = null) =>
        RoutedFlows.DecisionAsync(this, reference, Manager.Bind(ctx));

    /// <summary>Take the routing decision of an open intent again (with a new context, if given).</summary>
    public Task<Decision?> RefreshDecisionAsync(string reference, RoutingContext? routingContext = null, Ctx? ctx = null) =>
        RoutedFlows.RefreshDecisionAsync(this, reference, routingContext, Manager.Bind(ctx));

    /// <summary>What the rules would decide for a context, with the trace (nothing is stored).</summary>
    public Task<Decision> SimulateAsync(RoutingContext routingContext, Ctx? ctx = null) =>
        RoutedFlows.SimulateAsync(this, routingContext, Manager.Bind(ctx));

    /// <summary>Refund an amount in the intent's (base) currency of a payment presented in another currency.</summary>
    public Task<PaymentRefund> RefundInBaseAsync(string reference, Money baseAmount, RefundRequest request, Ctx? ctx = null) =>
        IntentFlows.RefundInBaseAsync(this, reference, baseAmount, request, Manager.Bind(ctx));
}
