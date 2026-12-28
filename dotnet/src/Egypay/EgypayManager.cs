using System.Collections.Concurrent;
using Egypay.Circuit;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Tenancy;
using Egypay.Webhooks;

namespace Egypay;

/// <summary>
/// The gateway manager: the configuration, the drivers, the credentials resolver, the circuit
/// breaker, the event dispatcher and (optionally) the database egypay's tables live in. Build
/// payments with <see cref="Payments"/>.
/// </summary>
public sealed partial class EgypayManager
{
    private readonly ConcurrentDictionary<string, IGateway> _gateways = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, IGateway> _fakes = new(StringComparer.Ordinal);
    private ICredentialsResolver _resolver = new ConfigCredentials();
    private IKeyStore? _keys;
    private IEventDispatcher? _events;
    private Database? _database;
    private ITenantResolver? _tenants;
    private IJobDispatcher? _queue;
    private IEgypayLogger _logger = NoopLogger.Instance;
    private Breaker _circuits;
    private IOwnerSettings? _settings;
    private IPaymentHooks _hooks = CorePaymentHooks.Instance;

    /// <summary>A manager for config with every registered driver (<see cref="EgypayConfig.Defaults"/> when omitted).</summary>
    public EgypayManager(EgypayConfig? config = null)
    {
        Config = config ?? EgypayConfig.Defaults();
        _settings = new ProviderOwnerSettings(this);
        _circuits = new Breaker((uint)Math.Clamp(Config.Routing.CircuitThreshold, 0, uint.MaxValue), TimeSpan.FromSeconds(Config.Routing.CircuitCooldown));
        foreach (var g in DriverRegistry.BuiltIn())
        {
            _gateways[g.Name] = g;
        }
    }

    /// <summary>The configuration (do not change it after the manager is in use).</summary>
    public EgypayConfig Config { get; }

    /// <summary>The database set with <see cref="SetDatabase"/> (null when none).</summary>
    public Database? Database => _database;

    /// <summary>The tenant resolver (null without tenancy).</summary>
    public ITenantResolver? Tenancy => _tenants;

    /// <summary>The queue webhook processing is dispatched on (null: processed during the request).</summary>
    public IJobDispatcher? Queue => _queue;

    /// <summary>The logger (a no-op logger when unset).</summary>
    public IEgypayLogger Log => _logger;

    /// <summary>The per-(owner, gateway) circuit breakers.</summary>
    public Breaker Circuits => _circuits;

    /// <summary>The event dispatcher (null: events go nowhere).</summary>
    public IEventDispatcher? Events => _events;

    /// <summary>The key store drivers that verify with fetched public keys read.</summary>
    public IKeyStore Keys => _keys ??= new HttpKeyStore();

    /// <summary>The owner settings source (null: none).</summary>
    public IOwnerSettings? OwnerSettings => _settings;

    /// <summary>The hooks the payment service calls into the cards and intents features through.</summary>
    public IPaymentHooks Hooks => _hooks;

    /// <summary>Run egypay's queries on db (a transaction already running on it is joined).</summary>
    public EgypayManager SetDatabase(Database? db)
    {
        _database = db;
        return this;
    }

    /// <summary>Where egypay's events are dispatched (null: nowhere).</summary>
    public EgypayManager SetEvents(IEventDispatcher? events)
    {
        _events = events;
        return this;
    }

    /// <summary>
    /// Enable tenants: URLs carry the tenant, and (unless <see cref="ResolveCredentialsWith"/>
    /// chose otherwise) each tenant's credentials come from its egypay data, never the central account.
    /// </summary>
    public EgypayManager SetTenancy(ITenantResolver? tenants)
    {
        _tenants = tenants;
        if (_resolver is ConfigCredentials && tenants is not null)
        {
            _resolver = new TenantCredentials(tenants);
        }
        return this;
    }

    /// <summary>How queued webhook processing is dispatched; without one it runs during the request.</summary>
    public EgypayManager SetQueue(IJobDispatcher? queue)
    {
        _queue = queue;
        return this;
    }

    /// <summary>The logger (null: the no-op logger).</summary>
    public EgypayManager SetLogger(IEgypayLogger? logger)
    {
        _logger = logger ?? NoopLogger.Instance;
        return this;
    }

    /// <summary>Where drivers that verify with fetched public keys read them.</summary>
    public EgypayManager SetKeyStore(IKeyStore keys)
    {
        _keys = keys;
        return this;
    }

    /// <summary>How each owner's gateway configs are resolved.</summary>
    public EgypayManager ResolveCredentialsWith(ICredentialsResolver resolver)
    {
        _resolver = resolver;
        return this;
    }

    /// <summary>Replace the circuit breaker provider calls go through (a shared store, other limits).</summary>
    public EgypayManager SetCircuitBreaker(Breaker breaker)
    {
        _circuits = breaker;
        return this;
    }

    /// <summary>
    /// Where owners' egypay settings come from (null: none). By default they come from the
    /// settings providers (see <see cref="SetSettingsProviders"/>).
    /// </summary>
    public EgypayManager SetOwnerSettings(IOwnerSettings? settings)
    {
        _settings = settings;
        return this;
    }

    /// <summary>Install the cards and intents hooks (null: the core's, which do nothing).</summary>
    public EgypayManager SetHooks(IPaymentHooks? hooks)
    {
        _hooks = hooks ?? CorePaymentHooks.Instance;
        return this;
    }

    /// <summary>Add (or replace) a driver under its own name.</summary>
    public EgypayManager Extend(IGateway g) => ExtendAs(g.Name, g);

    /// <summary>Add (or replace) a driver under name.</summary>
    public EgypayManager ExtendAs(string name, IGateway g)
    {
        _gateways[name] = g;
        return this;
    }

    /// <summary>
    /// Make the gateway named name use a fresh fake driver (whatever driver its config names) and
    /// return it, so a test can script the provider.
    /// </summary>
    public FakeGateway Fake(string name)
    {
        var g = new FakeGateway();
        _fakes[name] = g;
        return g;
    }

    /// <summary>Whether a driver is named name.</summary>
    public bool Has(string name) => _gateways.ContainsKey(name);

    /// <summary>The drivers' names, sorted.</summary>
    public List<string> Names() => _gateways.Keys.Order(StringComparer.Ordinal).ToList();

    /// <summary>The driver named name.</summary>
    public IGateway Gateway(string name) => _gateways.TryGetValue(name, out var g) ? g : throw Errors.UnknownDriver(name);

    /// <summary>ctx bound to egypay's database (as it is when no database was set).</summary>
    public Ctx Bind(Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return _database is null ? ctx : ctx.WithDatabase(_database);
    }

    /// <summary>Send an event to the dispatcher (nothing without one), outside any transaction.</summary>
    public async Task DispatchAsync(EgypayEvent e, Ctx? ctx = null)
    {
        var events = _events;
        if (events is null)
        {
            return;
        }
        await TransactionContext.OutsideAsync(() => events.DispatchAsync(e, ctx ?? Ctx.Background));
    }

    /// <summary>Send an event, logging a listener's error.</summary>
    internal async Task DispatchLoggedAsync(Ctx ctx, EgypayEvent e)
    {
        try
        {
            await DispatchAsync(e, ctx);
        }
        catch (Exception error)
        {
            _logger.Error("an egypay event listener failed", new Dictionary<string, object?> { ["error"] = error.Message });
        }
    }

    /// <summary>Serve egypay's routes (webhooks, callback, return, status) for a framework-free request.</summary>
    public Task<Http.HttpResponse> ServeAsync(Http.HttpRequest request, Ctx? ctx = null) => Http.Routes.ServeAsync(this, request, ctx);

    /// <summary>egypay's console commands.</summary>
    public List<Commands.ICommand> Commands() => Egypay.Commands.EgypayCommands.All(this);

    /// <summary>Run a command line ("egypay:reconcile --older-than 1").</summary>
    public Task<Commands.CommandResult> RunCommandAsync(string line, Ctx? ctx = null) => Egypay.Commands.EgypayCommands.RunAsync(this, line, ctx);

    /// <summary>The payment service on the current owner's records.</summary>
    public PaymentService Payments() => new(this);

    /// <summary>Gateway name of the owner ctx stands for.</summary>
    public Task<Driver> DriverAsync(string name, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return DriverForAsync(Owners.CurrentOwner(ctx), name, ctx);
    }

    /// <summary>Gateway name with owner's credentials.</summary>
    public async Task<Driver> DriverForAsync(string owner, string name, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        // Bound to egypay's database, so a resolver reading a settings table finds its connection.
        var config = await _resolver.ResolveAsync(Bind(ctx), owner, name, Config);
        if (config.Name.Length == 0)
        {
            config.Name = name;
        }
        if (config.Driver.Length == 0)
        {
            config.Driver = config.Name;
        }
        if (!_fakes.TryGetValue(name, out var g))
        {
            if (!_gateways.TryGetValue(config.Driver, out g) && !_gateways.TryGetValue(name, out g))
            {
                throw Errors.UnknownDriver(config.Driver);
            }
        }
        return new Driver(g, config, owner, _circuits, Keys);
    }

    /// <summary>
    /// The gateway a call without one uses: the tenant's own default (its egypay data's "default")
    /// inside a tenant, else the configured default.
    /// </summary>
    public async Task<string> DefaultDriverNameAsync(Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        if (Owners.CurrentTenant(ctx) is { } tenant && _tenants is not null)
        {
            try
            {
                var found = await _tenants.TenantAsync(ctx, tenant);
                if (Json.AsString(found?.Data?["default"]) is { Length: > 0 } name)
                {
                    return name;
                }
            }
            catch (Exception)
            {
                // the configured default
            }
        }
        return Config.Default;
    }

    /// <summary>A driver for an explicit config (no owner, no circuit).</summary>
    public Driver DriverWith(DriverConfig config) => new(Gateway(config.Driver), config, Owners.Central, null, Keys);

    /// <summary>Apply owner's egypay settings (per-gateway availability options) to a driver.</summary>
    internal async Task<Driver> WithOwnerSettingsAsync(Ctx ctx, string owner, Driver driver)
    {
        if (_settings is null)
        {
            return driver;
        }
        var applied = await _settings.ApplyAsync(Bind(ctx), owner, driver.Config.Clone());
        return applied is null ? driver : driver.WithConfig(applied);
    }

    // Storage.

    /// <summary>
    /// The database owner's rows live in under the configured storage: the tenant's own database
    /// with scoped storage and an <see cref="ITenantDatabases"/> resolver, else the central
    /// database (null when none was set: the caller's ctx decides).
    /// </summary>
    public Database? StorageDatabase(string owner, Ctx? ctx = null)
    {
        if (Config.Storage != StorageMode.Scoped || owner == Owners.Central)
        {
            return _database;
        }
        if (_tenants is ITenantDatabases databases && databases.TenantDatabase(ctx ?? Ctx.Background, owner) is { } tenant)
        {
            return tenant;
        }
        return _database;
    }

    /// <summary>ctx bound to the database owner's rows live in.</summary>
    internal Ctx Storage(Ctx ctx, string owner) => StorageDatabase(owner, ctx) is { } db ? ctx.WithDatabase(db) : ctx;
}
