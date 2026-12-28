using Egypay.Commands;
using Egypay.Db;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Http;
using Egypay.Migrations;
using Egypay.Tenancy;
using Egypay.Webhooks;

namespace Egypay;

/// <summary>How egypay is installed in an application (see <see cref="Package"/>).</summary>
public sealed class PackageOptions
{
    /// <summary>The configuration (default: the EGYPAY_* variables of <see cref="Env"/>).</summary>
    public EgypayConfig? Config { get; init; }

    /// <summary>Where the configuration is read from when <see cref="Config"/> is not given (default: the process environment).</summary>
    public Func<string, string?>? Env { get; init; }

    /// <summary>The application's database.</summary>
    public Database? Database { get; init; }

    /// <summary>Enables tenants (see <see cref="EgypayManager.SetTenancy"/>).</summary>
    public ITenantResolver? Tenancy { get; init; }

    /// <summary>Where egypay's events go.</summary>
    public IEventDispatcher? Events { get; init; }

    /// <summary>How queued webhook processing is dispatched.</summary>
    public IJobDispatcher? Queue { get; init; }

    /// <summary>Where egypay logs.</summary>
    public IEgypayLogger? Logger { get; init; }

    /// <summary>Adjusts the manager once it is built (extra drivers, a credentials resolver, settings providers…).</summary>
    public Action<EgypayManager>? Configure { get; init; }

    /// <summary>
    /// Leave egypay's migrations out of <see cref="Package.MigrateAsync"/> (with a database per
    /// tenant, run <see cref="EgypayMigrations.Tenant"/> in every tenant database instead). Unless
    /// EGYPAY_STORAGE is set, it also selects storage <c>scoped</c>.
    /// </summary>
    public bool WithoutMigrations { get; init; }
}

/// <summary>
/// egypay installed in an application: the manager on the application's database, its
/// migrations, its routes and its console commands. A framework integration builds on it (it
/// mounts <see cref="ServeAsync"/> under <see cref="Prefix"/> and registers the commands).
/// </summary>
public sealed class Package
{
    private readonly Database? _database;

    /// <summary>Install egypay as options say (the environment's configuration when omitted).</summary>
    public Package(PackageOptions? options = null)
    {
        options ??= new PackageOptions();
        var config = options.Config;
        if (config is null)
        {
            var env = options.Env ?? EgypayConfig.OsEnv;
            config = EgypayConfig.FromEnv(env);
            if (options.WithoutMigrations && string.IsNullOrEmpty(env("EGYPAY_STORAGE")))
            {
                config.Storage = StorageMode.Scoped;
            }
        }
        var manager = new EgypayManager(config);
        if (options.Database is not null)
        {
            manager.SetDatabase(options.Database);
        }
        if (options.Events is not null)
        {
            manager.SetEvents(options.Events);
        }
        if (options.Queue is not null)
        {
            manager.SetQueue(options.Queue);
        }
        if (options.Logger is not null)
        {
            manager.SetLogger(options.Logger);
        }
        if (options.Tenancy is not null)
        {
            manager.SetTenancy(options.Tenancy);
        }
        options.Configure?.Invoke(manager);
        Manager = manager;
        WithoutMigrations = options.WithoutMigrations;
        _database = options.Database;
    }

    /// <summary>The version of the egypay specification this package implements.</summary>
    public const string SpecVersion = EgypayInfo.SpecVersion;

    /// <summary>The installed manager.</summary>
    public EgypayManager Manager { get; }

    /// <summary>Whether egypay's migrations are left out of the application's.</summary>
    public bool WithoutMigrations { get; }

    /// <summary>The path egypay's routes live under (<c>/egypay/</c> by default).</summary>
    public string Prefix => "/" + Manager.Config.Prefix.Trim('/') + "/";

    /// <summary>Whether path (with or without a query) is one of egypay's (under <see cref="Prefix"/>, routes on).</summary>
    public bool Handles(string path) => Manager.Config.Routes && path.StartsWith(Prefix, StringComparison.Ordinal);

    /// <summary>The migrations egypay adds to the application's (none with <see cref="WithoutMigrations"/>).</summary>
    public IReadOnlyList<Migration> Migrations() => WithoutMigrations ? [] : EgypayMigrations.Central();

    /// <summary>Run egypay's migrations on the application's database (nothing with <see cref="WithoutMigrations"/> or without a database); how many ran.</summary>
    public Task<int> MigrateAsync() =>
        WithoutMigrations || _database is null ? Task.FromResult(0) : Migrator.MigrateAsync(_database, EgypayMigrations.Central());

    /// <summary>Serve one request to egypay's routes (404 when EGYPAY_ROUTES=false).</summary>
    public Task<HttpResponse> ServeAsync(HttpRequest request, Ctx? ctx = null) =>
        Manager.Config.Routes ? Manager.ServeAsync(request, ctx) : Task.FromResult(Routes.JsonError(404, "not found"));

    /// <summary>egypay's console commands.</summary>
    public List<ICommand> Commands() => Manager.Commands();

    /// <summary>Run one of egypay's console commands ("egypay:reconcile --older-than 1").</summary>
    public Task<CommandResult> CommandAsync(string line, Ctx? ctx = null) => Manager.RunCommandAsync(line, ctx);
}
