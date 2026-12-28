using Egypay.Cards;
using Egypay.Gateway;
using Egypay.Payouts;

namespace Egypay.Payments;

/// <summary>Saved cards and payouts of the service's scope.</summary>
public sealed partial class PaymentService
{
    /// <summary>The payout service for this scope.</summary>
    public PayoutService Payouts() => new(this);

    /// <summary>The active cards saved for customer in this scope, newest first.</summary>
    public Task<List<SavedCard>> SavedCardsAsync(string customer, Ctx? ctx = null) => SavedCards.ListAsync(this, customer, ctx ?? Ctx.Background);

    /// <summary>Forget a saved card (the token is erased).</summary>
    public Task DeleteSavedCardAsync(long id, Ctx? ctx = null) => SavedCards.DeleteAsync(this, id, ctx ?? Ctx.Background);

    /// <summary>
    /// Charge saved card cardId; the request's customer id must be the card's customer. It runs on
    /// the gateway that saved the card and is stored like any checkout.
    /// </summary>
    public Task<StartedPayment> ChargeSavedCardAsync(long cardId, CheckoutRequest request, Ctx? ctx = null) =>
        SavedCards.ChargeAsync(this, cardId, request, ctx ?? Ctx.Background);
}
