using Egypay.Cards;
using Egypay.Gateway;
using Egypay.Store;

namespace Egypay.Payments;

/// <summary>
/// The points where the saved-cards and intents features join the core payment flow. The core
/// implementation (<see cref="CorePaymentHooks"/>) keeps saved cards (<see cref="SavedCards"/>)
/// and has no intents; install others with <see cref="EgypayManager.SetHooks"/> (their card
/// methods must delegate to <see cref="SavedCards"/> to keep saved cards).
/// </summary>
public interface IPaymentHooks
{
    /// <summary>Before a checkout reaches the provider: reuse the provider customer saved for the request's customer.</summary>
    Task WithProviderCustomerAsync(Ctx ctx, string tenantId, string provider, CheckoutRequest request);

    /// <summary>
    /// Before a row is reserved: fill the intent and routing columns of an attempt (intentId and
    /// routed are null for a plain checkout).
    /// </summary>
    void FillRouted(object? routed, NewTransaction transaction, long? intentId);

    /// <summary>Inside the update's transaction: save the card a paid update carried.</summary>
    Task KeepCardAsync(PaymentService payments, Ctx ctx, Update update, Applied result);

    /// <summary>After a trusted paid webhook without a card: look the card up with an inquiry (best effort).</summary>
    Task LookUpCardAsync(PaymentService payments, Ctx ctx, string owner, WebhookEvent e, Driver driver, Applied result);

    /// <summary>Inside the completion claim's transaction: whether the payment's intent lets this attempt complete.</summary>
    Task<bool> IntentAllowsCompletionAsync(Ctx ctx, PaymentTransaction payment);

    /// <summary>Under the payment's lock: the review reason with the intent's checks added.</summary>
    Task<string> IntentReviewAsync(Ctx ctx, PaymentTransaction current, Update update, bool transition, PaymentStatus target, string review);
}

/// <summary>
/// The core's hooks: saved cards (<see cref="SavedCards"/>) and intents (<see cref="Intents.IntentFlows"/>). A replacement must
/// delegate its card and intent methods to them to keep saved cards and intents.
/// </summary>
public sealed class CorePaymentHooks : IPaymentHooks
{
    public static readonly CorePaymentHooks Instance = new();

    public Task WithProviderCustomerAsync(Ctx ctx, string tenantId, string provider, CheckoutRequest request) =>
        SavedCards.WithProviderCustomerAsync(ctx, tenantId, provider, request);

    public void FillRouted(object? routed, NewTransaction transaction, long? intentId) =>
        Intents.IntentFlows.FillRouted(routed, transaction, intentId);

    public Task KeepCardAsync(PaymentService payments, Ctx ctx, Update update, Applied result) => SavedCards.KeepCardAsync(payments, ctx, update, result);

    public Task LookUpCardAsync(PaymentService payments, Ctx ctx, string owner, WebhookEvent e, Driver driver, Applied result) =>
        SavedCards.LookUpCardAsync(payments, ctx, owner, e, driver, result);

    public Task<bool> IntentAllowsCompletionAsync(Ctx ctx, PaymentTransaction payment) =>
        Intents.IntentFlows.AllowsCompletionAsync(ctx, payment);

    public Task<string> IntentReviewAsync(Ctx ctx, PaymentTransaction current, Update update, bool transition, PaymentStatus target, string review) =>
        Intents.IntentFlows.ReviewAsync(ctx, current, update, transition, target, review);
}
