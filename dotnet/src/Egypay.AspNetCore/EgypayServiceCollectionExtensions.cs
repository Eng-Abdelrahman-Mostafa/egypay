using Egypay.Db;
using Egypay.Events;
using Egypay.Migrations;
using Egypay.Settings;
using Egypay.Tenancy;
using Egypay.Webhooks;
using Microsoft.AspNetCore.Authorization;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace Egypay.AspNetCore;

/// <summary>Registers egypay in an ASP.NET Core application.</summary>
public static class EgypayServiceCollectionExtensions
{
    /// <summary>
    /// Add egypay: the <see cref="EgypayManager"/> (a singleton), the per-request
    /// <see cref="EgypayContext"/>, the DI event dispatcher, the outbox worker, the startup
    /// migrations (when <see cref="EgypayOptions.Migrate"/>) and the routing admin authorization
    /// policy (denying every request until the application configures it). Settings come from the
    /// <c>Egypay</c> configuration section and <c>EGYPAY_*</c> environment variables.
    /// Register <see cref="ITenantResolver"/>, <see cref="IJobDispatcher"/> or
    /// <see cref="ICredentialsResolver"/> or <see cref="ISettingsProvider"/>s in DI to enable them.
    /// </summary>
    public static IServiceCollection AddEgypay(this IServiceCollection services, Action<EgypayOptions>? configure = null)
    {
        var options = services.AddOptions<EgypayOptions>();
        if (configure is not null)
        {
            options.Configure(configure);
        }
        services.AddHttpContextAccessor();
        services.TryAddSingleton<ServiceProviderEventDispatcher>();
        services.TryAddSingleton(BuildManager);
        services.TryAddScoped<EgypayContext>();
        services.AddHostedService<EgypayStartup>();
        services.AddHostedService<EgypayOutboxWorker>();
        services.AddAuthorization();
        // The routing admin policy denies every request unless the application defines it.
        services.AddOptions<AuthorizationOptions>().PostConfigure<IOptions<EgypayOptions>>((authorization, egypay) =>
        {
            var name = egypay.Value.AdminPolicy;
            if (authorization.GetPolicy(name) is null)
            {
                authorization.AddPolicy(name, p => p.RequireAssertion(_ => false));
            }
        });
        return services;
    }

    /// <summary>Add egypay, binding <see cref="EgypayOptions"/> from a configuration section too.</summary>
    public static IServiceCollection AddEgypay(this IServiceCollection services, IConfiguration section, Action<EgypayOptions>? configure = null)
    {
        services.AddOptions<EgypayOptions>().Bind(section);
        return services.AddEgypay(configure);
    }

    private static EgypayManager BuildManager(IServiceProvider sp)
    {
        var options = sp.GetRequiredService<IOptions<EgypayOptions>>().Value;
        var configuration = sp.GetService<IConfiguration>();
        var config = options.Config ?? EgypayConfig.FromEnv(ConfigurationEnv.Reader(configuration, options.ConfigurationSection));
        var manager = new EgypayManager(config);
        manager.SetLogger(new LoggerAdapter(sp.GetRequiredService<ILoggerFactory>().CreateLogger("Egypay")));
        manager.SetEvents(sp.GetRequiredService<ServiceProviderEventDispatcher>());
        if (DatabaseOf(options, configuration) is { } db)
        {
            manager.SetDatabase(db);
        }
        if (sp.GetService<ITenantResolver>() is { } tenants)
        {
            manager.SetTenancy(tenants);
        }
        if (sp.GetService<IJobDispatcher>() is { } queue)
        {
            manager.SetQueue(queue);
        }
        if (sp.GetService<ICredentialsResolver>() is { } credentials)
        {
            manager.ResolveCredentialsWith(credentials);
        }
        if (sp.GetService<IOwnerSettings>() is { } settings)
        {
            manager.SetOwnerSettings(settings);
        }
        if (sp.GetServices<ISettingsProvider>().ToArray() is { Length: > 0 } providers)
        {
            manager.SetSettingsProviders(providers);
        }
        options.Configure?.Invoke(sp, manager);
        return manager;
    }

    private static Database? DatabaseOf(EgypayOptions options, IConfiguration? configuration)
    {
        if (options.Database is not null)
        {
            return options.Database;
        }
        var connection = options.ConnectionString
            ?? configuration?.GetConnectionString("Egypay")
            ?? configuration?[options.ConfigurationSection + ":ConnectionString"];
        if (string.IsNullOrEmpty(connection))
        {
            return null;
        }
        return Database.Open(connection, options.Engine);
    }
}

/// <summary>Runs egypay's migrations at startup when <see cref="EgypayOptions.Migrate"/> is on.</summary>
internal sealed partial class EgypayStartup(EgypayManager manager, IOptions<EgypayOptions> options, ILogger<EgypayStartup> logger) : IHostedService
{
    public async Task StartAsync(CancellationToken cancellationToken)
    {
        if (!options.Value.Migrate || manager.Database is not { } db)
        {
            return;
        }
        var ran = await Migrator.MigrateAsync(db, EgypayMigrations.Central());
        if (ran > 0)
        {
            Migrated(logger, ran);
        }
    }

    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;

    [LoggerMessage(Level = LogLevel.Information, Message = "egypay ran {Count} migration(s)")]
    private static partial void Migrated(ILogger logger, int count);
}
