using Egypay.Migrations;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Diagnostics.HealthChecks;

namespace Egypay.AspNetCore;

/// <summary>
/// Healthy when egypay's database answers and has no pending migrations; degraded with pending
/// migrations; unhealthy when the database can't be reached. Without a database it reports healthy
/// (egypay runs without storage).
/// </summary>
public sealed class EgypayHealthCheck(EgypayManager manager) : IHealthCheck
{
    /// <inheritdoc/>
    public async Task<HealthCheckResult> CheckHealthAsync(HealthCheckContext context, CancellationToken cancellationToken = default)
    {
        if (manager.Database is not { } db)
        {
            return HealthCheckResult.Healthy("egypay runs without a database");
        }
        try
        {
            await db.QueryAsync("select 1 as ok", [], cancellationToken);
            var pending = await Migrator.PendingAsync(db, EgypayMigrations.Central());
            var data = new Dictionary<string, object> { ["engine"] = db.Engine.ToString(), ["pending_migrations"] = pending.Count };
            return pending.Count == 0
                ? HealthCheckResult.Healthy("egypay's database is up to date", data)
                : HealthCheckResult.Degraded($"{pending.Count} egypay migration(s) pending", null, data);
        }
        catch (Exception error) when (error is not OperationCanceledException)
        {
            return HealthCheckResult.Unhealthy("egypay's database is unreachable", error);
        }
    }
}

/// <summary>Registers <see cref="EgypayHealthCheck"/>.</summary>
public static class EgypayHealthCheckExtensions
{
    /// <summary>Add egypay's health check (name <c>egypay</c> unless given).</summary>
    public static IHealthChecksBuilder AddEgypay(this IHealthChecksBuilder builder, string name = EgypayDefaults.HealthCheck, IEnumerable<string>? tags = null) =>
        builder.AddCheck<EgypayHealthCheck>(name, HealthStatus.Unhealthy, tags ?? ["egypay", "database"]);
}
