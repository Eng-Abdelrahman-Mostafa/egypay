using Egypay.Db;
using Microsoft.AspNetCore.Http;

namespace Egypay.AspNetCore;

/// <summary>Resolves the tenant a request runs as (null or empty for the central application).</summary>
public delegate ValueTask<string?> TenantOfRequest(HttpContext context);

/// <summary>How egypay is set up in an ASP.NET Core application.</summary>
public sealed class EgypayOptions
{
    /// <summary>
    /// The configuration. When null it is read from the <see cref="ConfigurationSection"/> section
    /// of the application's configuration, with <c>EGYPAY_*</c> environment variables taking
    /// precedence (the same names every egypay port reads).
    /// </summary>
    public EgypayConfig? Config { get; set; }

    /// <summary>The configuration section egypay's settings live in (default <c>Egypay</c>).</summary>
    public string ConfigurationSection { get; set; } = "Egypay";

    /// <summary>The database egypay's tables live in (overrides <see cref="ConnectionString"/>).</summary>
    public Database? Database { get; set; }

    /// <summary>
    /// The database as a URL (<c>sqlite:app.db</c>, <c>mysql://…</c>, <c>postgres://…</c>) or, with
    /// <see cref="Engine"/>, an ADO.NET connection string. Default: <c>ConnectionStrings:Egypay</c>,
    /// then <c>Egypay:ConnectionString</c>.
    /// </summary>
    public string? ConnectionString { get; set; }

    /// <summary>The engine of an ADO.NET <see cref="ConnectionString"/> (null when it is a URL).</summary>
    public Engine? Engine { get; set; }

    /// <summary>Run egypay's migrations when the application starts (default false).</summary>
    public bool Migrate { get; set; }

    /// <summary>The tenant a request runs as (see <see cref="EgypayContext"/>); default: central.</summary>
    public TenantOfRequest? TenantOf { get; set; }

    /// <summary>The authorization policy the routing admin routes require (default <c>EgypayRoutingAdmin</c>).</summary>
    public string AdminPolicy { get; set; } = EgypayDefaults.AdminPolicy;

    /// <summary>Run the outbox and webhook-retry worker in the background (default true; needs a database).</summary>
    public bool OutboxWorker { get; set; } = true;

    /// <summary>How often the background worker runs (default one minute).</summary>
    public TimeSpan OutboxInterval { get; set; } = TimeSpan.FromMinutes(1);

    /// <summary>Adjusts the manager once it is built (extra drivers, fees, rules sources, fakes…).</summary>
    public Action<IServiceProvider, EgypayManager>? Configure { get; set; }
}

/// <summary>Names the integration uses.</summary>
public static class EgypayDefaults
{
    /// <summary>The default authorization policy of the routing admin routes.</summary>
    public const string AdminPolicy = "EgypayRoutingAdmin";

    /// <summary>The health check's name.</summary>
    public const string HealthCheck = "egypay";
}
