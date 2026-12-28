using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Egypay.Db;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Store;

namespace Egypay.Cards;

// Saved cards: a checkout with the `save_card` option asks the gateway to keep the card; when the
// payment settles with a verified card token (signed webhook or inquiry), egypay stores it
// (payment_saved_cards, token encrypted with the application key, one row per token) for the
// customer (the request's customer id). Later charges go through
// PaymentService.ChargeSavedCardAsync, on the gateway that saved the card, with the same checks
// and events as any payment.

/// <summary>A card saved for a customer (a payment_saved_cards row). The token is never serialized or printed.</summary>
public sealed class SavedCard
{
    public long Id { get; init; }

    /// <summary>The owner ('' for central).</summary>
    public string TenantId { get; init; } = "";

    /// <summary>The gateway that saved it (only it can charge it).</summary>
    public string Provider { get; init; } = "";

    /// <summary>The customer id given at checkout.</summary>
    public string Customer { get; init; } = "";

    /// <summary>The payment that saved it.</summary>
    public string Reference { get; init; } = "";

    /// <summary>active or deleted.</summary>
    public string Status { get; init; } = "";

    /// <summary>The token, encrypted (not serialized).</summary>
    [JsonIgnore]
    public string? Token { get; init; }

    [JsonIgnore]
    public string? TokenHash { get; init; }
    public string? LastFour { get; init; }
    public string? Brand { get; init; }
    public int? ExpiryMonth { get; init; }
    public int? ExpiryYear { get; init; }
    public bool IsDefault { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }

    /// <summary>The provider's customer the instrument belongs to (needed to charge it at Stripe).</summary>
    public string? ProviderCustomer { get; init; }

    /// <summary>card, or another saved instrument kind (paypal).</summary>
    public string Kind { get; init; } = "card";

    /// <summary>The card as JSON (no token).</summary>
    public JsonObject ToJson() => new()
    {
        ["id"] = Id,
        ["tenant_id"] = TenantId,
        ["provider"] = Provider,
        ["customer"] = Customer,
        ["reference"] = Reference,
        ["status"] = Status,
        ["last_four"] = LastFour,
        ["brand"] = Brand,
        ["expiry_month"] = ExpiryMonth,
        ["expiry_year"] = ExpiryYear,
        ["is_default"] = IsDefault,
        ["created_at"] = CreatedAt is { } c ? PaymentTransaction.Rfc3339Nano(c) : null,
        ["updated_at"] = UpdatedAt is { } u ? PaymentTransaction.Rfc3339Nano(u) : null,
        ["provider_customer"] = ProviderCustomer,
        ["kind"] = Kind,
    };

    public override string ToString() => $"SavedCard{{id: {Id}, provider: {Provider}, last_four: {LastFour}, token: [redacted]}}";

    internal static SavedCard Of(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        Provider = row.Text("provider"),
        Customer = row.Text("customer"),
        Reference = row.Text("reference"),
        Status = row.Text("status"),
        Token = row.TextOrNull("token"),
        TokenHash = row.TextOrNull("token_hash"),
        LastFour = row.TextOrNull("last_four"),
        Brand = row.TextOrNull("brand"),
        ExpiryMonth = row["expiry_month"] is null ? null : row.Int("expiry_month"),
        ExpiryYear = row["expiry_year"] is null ? null : row.Int("expiry_year"),
        IsDefault = row["is_default"] is not null && row.Bool("is_default"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
        ProviderCustomer = row.TextOrNull("provider_customer"),
        Kind = row.TextOrNull("kind") ?? "card",
    };
}

/// <summary>
/// The saved-card steps of the payment flow. <see cref="CorePaymentHooks"/> calls them; a
/// replacement <see cref="IPaymentHooks"/> must delegate its card methods here to keep saved cards.
/// </summary>
public static class SavedCards
{
    /// <summary>The table of the providers' customer ids kept for your customers.</summary>
    public const string ProviderCustomers = "payment_provider_customers";

    /// <summary>The customer id a payment was made for ('' when none).</summary>
    public static string CustomerIdOf(PaymentTransaction payment) =>
        payment.Customer is JsonObject customer && Json.AsString(customer["id"]) is { } id ? id : "";

    private static string TokenHash(string token) => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(token)));

    /// <summary>
    /// Store the card a paid payment saved (inside the settlement transaction, under the payment's
    /// row lock). Only payments that asked to save the card and name a customer keep it; the same
    /// token is stored once.
    /// </summary>
    private static async Task RememberCardAsync(PaymentService p, Ctx ctx, PaymentTransaction payment, CardToken card)
    {
        var asked = Json.IsTrue(payment.Metadata["egypay_save_card"]);
        var customer = CustomerIdOf(payment);
        if (!asked || customer.Length == 0 || card.Token.Length == 0)
        {
            return;
        }
        var hash = TokenHash(card.Token);
        var db = PaymentStore.DbOf(ctx);
        var known = await db.Table(PaymentStore.SavedCards)
            .Where("tenant_id", payment.TenantId)
            .Where("provider", payment.Provider)
            .Where("token_hash", hash)
            .Select("id")
            .FirstAsync(ctx.Cancellation);
        if (known is not null)
        {
            return;
        }
        string token;
        try
        {
            token = p.Manager.Encrypter().EncryptString(card.Token);
        }
        catch (Exception error)
        {
            throw Errors.Config($"cannot encrypt a card token: {error.Message}");
        }
        var at = ctx.Now();
        await db.InsertOrIgnoreAsync(PaymentStore.SavedCards, new Values
        {
            ["tenant_id"] = payment.TenantId,
            ["provider"] = payment.Provider,
            ["customer"] = customer,
            ["reference"] = payment.Reference,
            ["status"] = "active",
            ["token"] = token,
            ["token_hash"] = hash,
            ["last_four"] = card.LastFour,
            ["brand"] = card.Brand,
            ["expiry_month"] = card.ExpiryMonth is { } month ? (long)month : null,
            ["expiry_year"] = card.ExpiryYear is { } year ? (long)year : null,
            ["is_default"] = false,
            ["provider_customer"] = card.ProviderCustomer,
            ["kind"] = card.Kind.Length == 0 ? "card" : card.Kind,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        if (card.ProviderCustomer is { } providerCustomer)
        {
            await RememberProviderCustomerAsync(ctx, payment, providerCustomer);
        }
    }

    /// <summary>Keep the provider's customer id for one of your customers (the first one wins).</summary>
    private static async Task RememberProviderCustomerAsync(Ctx ctx, PaymentTransaction payment, string providerCustomer)
    {
        var customer = CustomerIdOf(payment);
        if (customer.Length == 0)
        {
            return;
        }
        var at = ctx.Now();
        await PaymentStore.DbOf(ctx).InsertOrIgnoreAsync(ProviderCustomers, new Values
        {
            ["tenant_id"] = payment.TenantId,
            ["provider"] = payment.Provider,
            ["customer"] = customer,
            ["provider_customer_id"] = providerCustomer,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
    }

    /// <summary>The provider's customer id kept for customer ('' when none).</summary>
    public static async Task<string> KnownProviderCustomerAsync(Ctx ctx, string tenantId, string provider, string customer)
    {
        var row = await PaymentStore.DbOf(ctx).Table(ProviderCustomers)
            .Where("tenant_id", tenantId)
            .Where("provider", provider)
            .Where("customer", customer)
            .Select("provider_customer_id")
            .FirstAsync(ctx.Cancellation);
        return row?.TextOrNull("provider_customer_id") ?? "";
    }

    /// <summary>
    /// Give a provider that keeps customers (Stripe) the one it made for the request's customer,
    /// unless the request names one.
    /// </summary>
    public static async Task WithProviderCustomerAsync(Ctx ctx, string tenantId, string provider, CheckoutRequest request)
    {
        var id = request.Customer.Id;
        if (string.IsNullOrEmpty(id) || request.Options.ContainsKey("provider_customer"))
        {
            return;
        }
        var known = await KnownProviderCustomerAsync(ctx, tenantId, provider, id);
        if (known.Length == 0)
        {
            return;
        }
        var options = (JsonObject)request.Options.DeepClone();
        options["provider_customer"] = known;
        request.Options = options;
    }

    /// <summary>Whether payment already saved a card.</summary>
    private static async Task<bool> SavedByAsync(Ctx ctx, PaymentTransaction payment) =>
        await PaymentStore.DbOf(ctx).Table(PaymentStore.SavedCards)
            .Where("tenant_id", payment.TenantId)
            .Where("provider", payment.Provider)
            .Where("reference", payment.Reference)
            .Select("id")
            .FirstAsync(ctx.Cancellation) is not null;

    /// <summary>
    /// Store the card an update reports for a paid payment (on the transition, or by a later
    /// inquiry that looked it up): kept once per token. It runs in the settlement transaction.
    /// </summary>
    public static async Task KeepCardAsync(PaymentService p, Ctx ctx, Update u, Applied result)
    {
        if (u.Card is not { } card || result.Mismatch || result.Payment is not { } payment || u.Status != PaymentStatus.Paid || payment.Status != PaymentStatus.Paid)
        {
            return;
        }
        await RememberCardAsync(p, ctx, payment, card);
    }

    /// <summary>
    /// The best-effort card lookup after a signed paid webhook that carried no card, for a payment
    /// that asked to save one: the driver's inquiry is where it finds the card. A failed lookup is
    /// logged (the next webhook or a sync tries again).
    /// </summary>
    public static async Task LookUpCardAsync(PaymentService p, Ctx ctx, string owner, WebhookEvent e, Driver driver, Applied result)
    {
        var payment = result.Payment;
        if (e.Kind != WebhookKind.Payment
            || e.Card is not null
            || e.Status != PaymentStatus.Paid
            || result.Mismatch
            || payment is null
            || payment.Status != PaymentStatus.Paid
            || payment.Ref().SaveCardFor is null
            || !driver.Capabilities.Supports("inquire"))
        {
            return;
        }
        try
        {
            if (await SavedByAsync(p.In(ctx, owner), payment))
            {
                return;
            }
        }
        catch (Exception)
        {
            return;
        }
        try
        {
            await p.SyncPaymentAsync(ctx, payment);
        }
        catch (Exception error)
        {
            p.Manager.Log.Warn("egypay saved card lookup failed", new Dictionary<string, object?>(StringComparer.Ordinal)
            {
                ["reference"] = payment.Reference,
                ["error"] = error.Message,
            });
        }
    }

    /// <summary>The active cards saved for customer in p's scope, newest first.</summary>
    internal static async Task<List<SavedCard>> ListAsync(PaymentService p, string customer, Ctx ctx)
    {
        var owner = p.Owner(ctx);
        var sctx = p.In(ctx, owner);
        var rows = await PaymentStore.DbOf(sctx).Table(PaymentStore.SavedCards)
            .Where("tenant_id", owner)
            .Where("customer", customer)
            .Where("status", "active")
            .OrderByDesc("id")
            .GetAsync(sctx.Cancellation);
        return rows.Select(SavedCard.Of).ToList();
    }

    private static async Task<SavedCard> FindAsync(PaymentService p, Ctx ctx, string owner, long id)
    {
        var sctx = p.In(ctx, owner);
        var row = await PaymentStore.DbOf(sctx).Table(PaymentStore.SavedCards)
            .Where("tenant_id", owner)
            .Where("id", id)
            .Where("status", "active")
            .FirstAsync(sctx.Cancellation);
        return row is null ? throw Errors.NotFound($"saved card #{id}") : SavedCard.Of(row);
    }

    /// <summary>Forget a saved card (the token is erased).</summary>
    internal static async Task DeleteAsync(PaymentService p, long id, Ctx ctx)
    {
        var owner = p.Owner(ctx);
        var card = await FindAsync(p, ctx, owner, id);
        var sctx = p.In(ctx, owner);
        await PaymentStore.DbOf(sctx).Table(PaymentStore.SavedCards)
            .Where("id", card.Id)
            .UpdateAsync(new Values { ["status"] = "deleted", ["token"] = null, ["updated_at"] = sctx.Now() }, sctx.Cancellation);
    }

    /// <summary>
    /// Charge saved card cardId; the request's customer id must be the card's customer. It runs on
    /// the gateway that saved the card and is stored like any checkout.
    /// </summary>
    internal static async Task<StartedPayment> ChargeAsync(PaymentService p, long cardId, CheckoutRequest request, Ctx ctx)
    {
        var owner = p.Owner(ctx);
        var card = await FindAsync(p, ctx, owner, cardId);
        if (request.Customer.Id is null || request.Customer.Id != card.Customer)
        {
            throw Errors.InvalidRequest("the card belongs to another customer");
        }
        string token;
        try
        {
            token = p.Manager.Encrypter().DecryptString(card.Token ?? "");
        }
        catch (Exception error)
        {
            throw Errors.Config($"cannot decrypt a card token: {error.Message}");
        }
        var instrument = new CardToken
        {
            Token = token,
            Kind = card.Kind,
            ProviderCustomer = card.ProviderCustomer,
            LastFour = card.LastFour,
            Brand = card.Brand,
        };
        return await p.StartAttemptAsync(ctx, owner, card.Provider, request, null, instrument, null);
    }
}
