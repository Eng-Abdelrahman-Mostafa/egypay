using Egypay.Fees;
using Egypay.Fx;
using Egypay.Gateway;
using Egypay.Routing;

namespace Egypay
{
    /// <summary>The routing rules, FX and admin settings of the routed checkout.</summary>
    public sealed partial class RoutingConfig
    {
        /// <summary>The central routing rules from the configuration; null without any.</summary>
        public RuleSet? Rules { get; set; }

        /// <summary>Why the configured rules couldn't be read: routing fails closed until it is fixed.</summary>
        public string RulesError { get; set; } = "";

        /// <summary>Read rules from the payment_routing_rules table too (EGYPAY_ROUTING_RULES_TABLE).</summary>
        public bool RulesTable { get; set; }

        /// <summary>Serve the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES).</summary>
        public bool AdminRoutes { get; set; }

        /// <summary>The FX settings (EGYPAY_FX_ROUNDING, EGYPAY_FX_MARKUP_BPS, EGYPAY_FX_QUOTE_TTL).</summary>
        public FxSettings Fx { get; set; } = FxSettings.Default;

        /// <summary>Static exchange rates (EGYPAY_FX_RATES).</summary>
        public string Rates { get; set; } = "";

        partial void CloneMore(RoutingConfig copy)
        {
            // RuleSet is shared (it is not changed after reading); FxSettings is immutable.
        }
    }

    public sealed partial class EgypayConfig
    {
        static partial void ReadRoutingEnv(Func<string, string?> env, RoutingConfig routing)
        {
            void ReadRules(string text)
            {
                try
                {
                    routing.Rules = RuleSet.Parse(text);
                    routing.RulesError = "";
                }
                catch (EgypayException error)
                {
                    routing.Rules = null;
                    routing.RulesError = error.Message;
                }
            }
            var inline = env("EGYPAY_ROUTING_RULES");
            var path = env("EGYPAY_ROUTING_RULES_PATH");
            if (inline is not null && inline.Trim().Length > 0)
            {
                ReadRules(inline);
            }
            else if (path is not null && path.Trim().Length > 0)
            {
                string text;
                try
                {
                    text = File.ReadAllText(path.Trim());
                }
                catch (Exception error) when (error is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
                {
                    routing.RulesError = $"cannot read {path.Trim()}: {error.Message}";
                    text = "";
                }
                if (routing.RulesError.Length == 0)
                {
                    ReadRules(text);
                }
            }
            if (EnvBool(env, "EGYPAY_ROUTING_RULES_TABLE") is { } table)
            {
                routing.RulesTable = table;
            }
            if (EnvBool(env, "EGYPAY_ROUTING_ADMIN_ROUTES") is { } admin)
            {
                routing.AdminRoutes = admin;
            }
            if (env("EGYPAY_FX_RATES") is { } rates)
            {
                routing.Rates = rates.Trim();
            }
            if (env("EGYPAY_FX_ROUNDING") is { } rounding && Roundings.FromWire(rounding.Trim().ToLowerInvariant()) is { } mode)
            {
                routing.Fx = routing.Fx with { Rounding = mode };
            }
            if (EnvUint(env, "EGYPAY_FX_MARKUP_BPS") is { } markup && markup <= uint.MaxValue)
            {
                routing.Fx = routing.Fx with { MarkupBps = (uint)markup };
            }
            if (EnvUint(env, "EGYPAY_FX_QUOTE_TTL") is { } ttl)
            {
                routing.Fx = routing.Fx with { QuoteTtlSeconds = Math.Max(ttl, 60) };
            }
        }
    }
}

namespace Egypay.Routing
{
    /// <summary>What the routing admin gate sees of a request.</summary>
    /// <param name="Method">The HTTP method (upper case).</param>
    /// <param name="Action"><c>simulate</c>, <c>validate</c>, <c>rules.list</c> or <c>rules.put</c>.</param>
    /// <param name="Tenant">The tenant in the URL ('' for the central application).</param>
    /// <param name="Headers">The request headers by lower-cased name.</param>
    public sealed record AdminRequest(string Method, string Action, string Tenant, IReadOnlyDictionary<string, string> Headers)
    {
        /// <summary>A header's value ('' when absent).</summary>
        public string Header(string name) => Headers.TryGetValue(name.ToLowerInvariant(), out var v) ? v : "";
    }

    /// <summary>Admits a routing admin request: the actor's name, or null to answer 403.</summary>
    public delegate Task<string?> AdminGate(AdminRequest request, Ctx ctx);

    /// <summary>The manager's routing state: fees, exchange rates, rule sources and the admin gate.</summary>
    internal sealed class RoutingState
    {
        private Rates? _rates;

        public FeeSchedule Fees { get; set; } = new();

        public List<IRulesSource> Sources { get; set; } = [];

        public bool Explicit { get; set; }

        public AdminGate? Gate { get; set; }

        /// <summary>A state, with the routing admin routes and commands registered.</summary>
        public static RoutingState Create()
        {
            RoutingAdmin.EnsureRegistered();
            return new RoutingState();
        }

        /// <summary>The rate source: the one set, else the static rates of the configuration (none when unreadable).</summary>
        public Rates RatesFor(EgypayConfig config)
        {
            if (_rates is { } rates)
            {
                return rates;
            }
            Rates made = new();
            if (config.Routing.Rates.Length > 0)
            {
                try
                {
                    made = new Rates(StaticRates.Parse(config.Routing.Rates));
                }
                catch (EgypayException)
                {
                    // unreadable rates: no rate source
                }
            }
            return _rates = made;
        }

        public void SetRates(Rates rates) => _rates = rates;
    }
}
