using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>A refund the fake made.</summary>
public sealed record FakeRefund(string Reference, Money Amount);

/// <summary>A charge of a saved card the fake made.</summary>
public sealed record FakeSavedCardCharge(string Reference, string Token);

/// <summary>
/// An in-memory driver for tests (R18): checkouts redirect to
/// <c>https://fake.egypay.test/checkout/&lt;reference&gt;</c>, webhooks are signed with
/// HMAC-SHA256 of the body in the <c>x-egypay-fake-signature</c> header, and every call is
/// recorded so tests can assert on it. Failures can be scripted with <see cref="FailNext"/> and
/// <see cref="FailCheckouts"/>. Its state lives in the instance; a fresh one is empty.
/// </summary>
public sealed class FakeGateway : GatewayBase
{
    /// <summary>The header carrying a fake webhook's signature.</summary>
    public const string SignatureHeader = "x-egypay-fake-signature";

    /// <summary>The webhook secret of <see cref="TestConfig"/>.</summary>
    public const string TestSecret = "egypay-fake-webhook-secret";

    private readonly object _lock = new();
    private readonly Dictionary<string, PaymentStatus> _statuses = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Money> _amounts = new(StringComparer.Ordinal);
    private readonly List<CheckoutRequest> _checkouts = [];
    private readonly List<FakeRefund> _refunds = [];
    private readonly List<string> _voids = [];
    private readonly List<string> _inquiries = [];
    private readonly Dictionary<string, CardToken> _cards = new(StringComparer.Ordinal);
    private readonly List<FakeSavedCardCharge> _charges = [];
    private Exception? _failNext;
    private Exception? _failCheckouts;

    public FakeGateway()
        : base("fake")
    {
    }

    /// <summary>The fake driver's configuration with the test secret.</summary>
    public static DriverConfig TestConfig() => new DriverConfig("fake").Credential("secret", TestSecret);

    /// <summary>The card token a saving checkout of a reference stores.</summary>
    public static string TokenFor(string reference) => "tok_" + reference;

    /// <summary>A request carrying payload signed with secret.</summary>
    public static IncomingRequest Webhook(string secret, JsonNode? payload)
    {
        var body = Json.EncodeBytes(payload);
        var sig = Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), body);
        return IncomingRequest.Post(body).WithHeader("content-type", "application/json").WithHeader(SignatureHeader, sig);
    }

    /// <summary>A signed <c>paid</c> webhook for a reference.</summary>
    public static IncomingRequest PaidWebhook(string reference, Money amount) => Webhook(TestSecret, new JsonObject
    {
        ["event_id"] = "evt_" + reference + "_paid",
        ["reference"] = reference,
        ["transaction_id"] = "txn_" + reference,
        ["status"] = "paid",
        ["amount_minor"] = amount.Minor,
        ["currency"] = amount.Currency,
    });

    /// <summary>Set what inquire reports for a reference.</summary>
    public void SetStatus(string reference, PaymentStatus status)
    {
        lock (_lock)
        {
            _statuses[reference] = status;
        }
    }

    /// <summary>Set the amount inquire reports for a reference.</summary>
    public void SetAmount(string reference, Money amount)
    {
        lock (_lock)
        {
            _amounts[reference] = amount;
        }
    }

    /// <summary>Make the next provider call fail with an error.</summary>
    public void FailNext(Exception? error)
    {
        lock (_lock)
        {
            _failNext = error;
        }
    }

    /// <summary>Make every checkout fail with an error until <see cref="ClearCheckoutFailures"/>.</summary>
    public void FailCheckouts(Exception? error)
    {
        lock (_lock)
        {
            _failCheckouts = error;
        }
    }

    /// <summary>Stop <see cref="FailCheckouts"/>.</summary>
    public void ClearCheckoutFailures() => FailCheckouts(null);

    /// <summary>The saved-card charges made.</summary>
    public IReadOnlyList<FakeSavedCardCharge> SavedCardCharges()
    {
        lock (_lock)
        {
            return [.. _charges];
        }
    }

    /// <summary>Record a refund as if the fake had made it.</summary>
    public void RecordRefund(string reference, Money amount)
    {
        lock (_lock)
        {
            _refunds.Add(new FakeRefund(reference, amount));
        }
    }

    /// <summary>The checkout requests made.</summary>
    public IReadOnlyList<CheckoutRequest> Checkouts()
    {
        lock (_lock)
        {
            return [.. _checkouts];
        }
    }

    /// <summary>The refunds made.</summary>
    public IReadOnlyList<FakeRefund> Refunds()
    {
        lock (_lock)
        {
            return [.. _refunds];
        }
    }

    /// <summary>The references voided.</summary>
    public IReadOnlyList<string> Voids()
    {
        lock (_lock)
        {
            return [.. _voids];
        }
    }

    /// <summary>The references inquired.</summary>
    public IReadOnlyList<string> Inquiries()
    {
        lock (_lock)
        {
            return [.. _inquiries];
        }
    }

    // Callers hold the lock.
    private void TakeFailure()
    {
        var error = _failNext;
        _failNext = null;
        if (error is not null)
        {
            throw error;
        }
    }

    public override ConfigKeys ConfigKeys { get; } = new(["secret"], [], ["secret"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations =
        [
            Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Capture,
            Operation.Cancel, Operation.Webhook, Operation.Return, Operation.ChargeSavedCard,
        ],
        Methods = ["card", "wallet", "fawry_reference", "kiosk", "bnpl", "meeza"],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    /// <summary>Record the request and redirect to the fake checkout page (or a reference code for reference-code methods).</summary>
    public override Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        request.Validate();
        lock (_lock)
        {
            if (_failCheckouts is not null)
            {
                throw _failCheckouts;
            }
            TakeFailure();
            _checkouts.Add(request.Clone());
            var v = request.Options["save_card"];
            if (Json.IsTrue(v) || Json.AsString(v) == "true")
            {
                _cards[request.Reference] = new CardToken { Token = TokenFor(request.Reference), LastFour = "4242", Brand = "visa" };
            }
            _amounts.TryAdd(request.Reference, request.Amount);
        }
        CheckoutAction action = new CheckoutAction.Redirect("https://fake.egypay.test/checkout/" + request.Reference);
        if (request.PrimaryMethod is { IsReferenceCode: true } method)
        {
            var network = method.Type == MethodKind.Kiosk ? "kiosk" : "fawry";
            var n = Encoding.UTF8.GetByteCount(request.Reference) * 1000L + 7;
            action = new CheckoutAction.ReferenceCode("9" + n.ToString(CultureInfo.InvariantCulture).PadLeft(8, '0'), network, null, null);
        }
        return Task.FromResult(new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = "fake_" + request.Reference,
            Status = PaymentStatus.Pending,
            Action = action,
            Amount = request.Amount,
            RawRequest = request.ToJson(),
            RawResponse = new JsonObject { ["id"] = "fake_" + request.Reference },
        });
    }

    /// <summary>Report the scripted status (pending by default), with the fake's refunds applied.</summary>
    public override Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        lock (_lock)
        {
            TakeFailure();
            _inquiries.Add(payment.Reference);
            var status = _statuses.TryGetValue(payment.Reference, out var s) ? s : PaymentStatus.Pending;
            var amount = _amounts.TryGetValue(payment.Reference, out var a) ? a : payment.Amount;
            long refunded = 0;
            foreach (var r in _refunds)
            {
                if (r.Reference == payment.Reference)
                {
                    refunded += r.Amount.Minor;
                }
            }
            _cards.TryGetValue(payment.Reference, out var card);
            if (refunded > 0 && status.IsPaid())
            {
                status = refunded >= amount.Minor ? PaymentStatus.Refunded : PaymentStatus.PartiallyRefunded;
            }
            return Task.FromResult(new Inquiry
            {
                Status = status,
                RawStatus = status.Wire(),
                Card = status.IsPaid() && card is not null ? card with { } : null,
                Refunded = refunded > 0 ? new Money(refunded, amount.Currency) : null,
                Reference = payment.Reference,
                ProviderReference = "fake_" + payment.Reference,
                TransactionId = "txn_" + payment.Reference,
                Amount = amount,
                Raw = new JsonObject { ["status"] = status.Wire() },
            });
        }
    }

    /// <summary>Charge a token made by a saving checkout (tok_...): the payment is paid at once.</summary>
    public override Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card)
    {
        lock (_lock)
        {
            TakeFailure();
            if (!card.Token.StartsWith("tok_", StringComparison.Ordinal))
            {
                throw Errors.Provider(config.Name, 422, "invalid_token", "unknown card token");
            }
            _charges.Add(new FakeSavedCardCharge(request.Reference, card.Token));
            _checkouts.Add(request.Clone());
            _amounts[request.Reference] = request.Amount;
            _statuses[request.Reference] = PaymentStatus.Paid;
        }
        return Task.FromResult(new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = "fake_" + request.Reference,
            Status = PaymentStatus.Paid,
            Action = new CheckoutAction.AwaitApproval("saved_card", null),
            Amount = request.Amount,
            RawRequest = new JsonObject { ["reference"] = request.Reference, ["token"] = Secret.Redacted },
            RawResponse = new JsonObject { ["status"] = "paid" },
        });
    }

    /// <summary>Record the refund.</summary>
    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        lock (_lock)
        {
            TakeFailure();
            _refunds.Add(new FakeRefund(payment.Reference, request.Amount));
        }
        return Task.FromResult(new OperationResult
        {
            Status = OperationStatus.Succeeded,
            ProviderId = "fake_refund_" + request.RefundReference,
            Amount = request.Amount,
            Raw = new JsonObject { ["refunded"] = request.Amount.Minor },
        });
    }

    /// <summary>Record the void.</summary>
    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        lock (_lock)
        {
            TakeFailure();
            _voids.Add(payment.Reference);
        }
        return Task.FromResult(new OperationResult
        {
            Status = OperationStatus.Succeeded,
            ProviderId = "fake_void_" + payment.Reference,
            Amount = payment.Amount,
            Raw = new JsonObject { ["voided"] = true },
        });
    }

    /// <summary>Capture an amount.</summary>
    public override Task<OperationResult> CaptureAsync(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount)
    {
        lock (_lock)
        {
            TakeFailure();
        }
        return Task.FromResult(new OperationResult
        {
            Status = OperationStatus.Succeeded,
            ProviderId = "fake_capture_" + payment.Reference,
            Amount = amount,
            Raw = new JsonObject { ["captured"] = amount.Minor },
        });
    }

    /// <summary>Mark the payment cancelled at the fake.</summary>
    public override Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        lock (_lock)
        {
            TakeFailure();
            _statuses[payment.Reference] = PaymentStatus.Cancelled;
        }
        return Task.FromResult(new OperationResult
        {
            Status = OperationStatus.Succeeded,
            ProviderId = null,
            Amount = payment.Amount,
            Raw = new JsonObject { ["cancelled"] = true },
        });
    }

    /// <summary>Verify the HMAC-SHA256 signature and read the event.</summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var secret = config.Secret("secret");
        var received = request.Header(SignatureHeader) ?? throw Errors.MissingSignature(config.Name);
        if (!Digests.HexEq(Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), request.Body), received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var payload = request.Json(config.Name);
        string? Field(string key) => Json.AsString(Json.Get(payload, key));
        var raw = Field("status") ?? throw Errors.Decode(config.Name, "`status` is missing");
        var status = Statuses.Parse(raw);
        var currency = Field("currency") is { } code ? Currencies.Parse(code) : "EGP";
        var reference = Field("reference");
        Money? amount = null;
        var minorNode = Json.Get(payload, "amount_minor");
        if (Json.Kind(minorNode) == System.Text.Json.JsonValueKind.Number && Json.ToLong(minorNode) is { } n)
        {
            amount = new Money(n, currency);
        }
        var token = Field("card_token");
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = status.Wire(),
            EventKey = Field("event_id") ?? Digests.Sha256Hex(request.Body),
            Kind = Field("kind") switch
            {
                "refund" => WebhookKind.Refund,
                "void" => WebhookKind.Void,
                _ => WebhookKind.Payment,
            },
            Reference = reference,
            TransactionId = Field("transaction_id"),
            ProviderReference = reference is null ? null : "fake_" + reference,
            Amount = amount,
            Card = token is null ? null : new CardToken { Token = token, LastFour = Field("card_last_four"), Brand = Field("card_brand") },
            Raw = Redact.Value(payload, config.SecretValues()),
        });
    }

    /// <summary>Read the reference; the fake doesn't sign returns.</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Task.FromResult(new ReturnOutcome { Reference = request.Fields().TryGetValue("reference", out var r) ? r : null });
}
