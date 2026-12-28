using System.Collections.Concurrent;
using Egypay.Gateway;
using Egypay.Payouts;
using Egypay.Settings;

namespace Egypay;

/// <summary>The application encrypter (saved card tokens, payout destinations) and the payout drivers.</summary>
public sealed partial class EgypayManager
{
    private readonly Lazy<ConcurrentDictionary<string, IPayoutGateway>> _payouts = new(() =>
    {
        var payouts = new ConcurrentDictionary<string, IPayoutGateway>(StringComparer.Ordinal);
        foreach (var g in FakePayouts.BuiltIn())
        {
            payouts[g.Name] = g;
        }
        return payouts;
    });

    private Crypt? _crypt;

    /// <summary>The encrypter of saved card tokens and payout destinations (null: APP_KEY from the environment).</summary>
    public EgypayManager SetEncrypter(Crypt? crypt)
    {
        _crypt = crypt;
        return this;
    }

    /// <summary>The application encrypter: the one set with <see cref="SetEncrypter"/>, else APP_KEY from the environment.</summary>
    public Crypt Encrypter() => _crypt ?? Crypt.FromEnv();

    /// <summary>Add (or replace) a payout driver under its name.</summary>
    public EgypayManager ExtendPayouts(IPayoutGateway g)
    {
        _payouts.Value[g.Name] = g;
        return this;
    }

    /// <summary>The payout driver named driver.</summary>
    public IPayoutGateway PayoutGateway(string driver) =>
        _payouts.Value.TryGetValue(driver, out var g) ? g : throw Errors.UnknownDriver(driver);
}
