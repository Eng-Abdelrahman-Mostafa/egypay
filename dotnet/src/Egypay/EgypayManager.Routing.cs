using Egypay.Fees;
using Egypay.Fx;
using Egypay.Routing;
using Egypay.Settings;

namespace Egypay;

public sealed partial class EgypayManager
{
    private readonly RoutingState _routing = RoutingState.Create();

    /// <summary>The fee schedule (gateway costs, commissions, customer surcharges).</summary>
    public FeeSchedule Fees => _routing.Fees;

    /// <summary>Replace the fee schedule (null: an empty one).</summary>
    public EgypayManager SetFees(FeeSchedule? schedule)
    {
        _routing.Fees = schedule ?? new FeeSchedule();
        return this;
    }

    /// <summary>The exchange-rate source (static rates from EGYPAY_FX_RATES unless replaced).</summary>
    public Rates Rates => _routing.RatesFor(Config);

    /// <summary>Replace the exchange-rate source (null: none).</summary>
    public EgypayManager SetRates(IRateSource? source)
    {
        _routing.SetRates(new Rates(source));
        return this;
    }

    /// <summary>Replace where routing rules come from, in order.</summary>
    public EgypayManager SetRulesSources(params IRulesSource[] sources)
    {
        _routing.Sources = [.. sources];
        _routing.Explicit = true;
        return this;
    }

    /// <summary>
    /// Where routing rules come from: the sources set with <see cref="SetRulesSources"/>, else the
    /// configured rules (EGYPAY_ROUTING_RULES), the egypay.routing_rules setting of the settings
    /// providers, and the payment_routing_rules table when EGYPAY_ROUTING_RULES_TABLE is on.
    /// </summary>
    public List<IRulesSource> RulesSources()
    {
        if (_routing.Explicit)
        {
            return [.. _routing.Sources];
        }
        var routing = Config.Routing;
        var list = new List<IRulesSource>();
        if (routing.Rules is not null || routing.RulesError.Length > 0)
        {
            list.Add(ConfigRules.From(routing));
        }
        list.Add(new SettingsRules(SettingsProviders));
        if (routing.RulesTable)
        {
            list.Add(new DatabaseRules());
        }
        return list;
    }

    /// <summary>Install the gate of the routing admin routes (without one they answer 403).</summary>
    public EgypayManager SetRoutingAdminGate(AdminGate? gate)
    {
        _routing.Gate = gate;
        return this;
    }

    /// <summary>The gate of the routing admin routes (null: none, every request is refused).</summary>
    public AdminGate? RoutingAdminGate => _routing.Gate;

    /// <summary>owner's gateway order from its settings (null: no settings provider, the configured route applies).</summary>
    internal async Task<Route?> OwnerRouteOrderAsync(Gateway.Ctx ctx, string owner) =>
        (await OwnerSettingsAsync(owner, ctx))?.RouteOrder();
}
