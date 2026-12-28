using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace Egypay.AspNetCore;

/// <summary>
/// The background worker: every <see cref="EgypayOptions.OutboxInterval"/> it delivers the payment
/// events whose delivery failed (<c>egypay:outbox</c>) and retries the webhooks whose processing
/// failed (<c>egypay:webhooks:retry</c>), for the central application and, with tenancy, every
/// tenant. Off without a database or when <see cref="EgypayOptions.OutboxWorker"/> is false.
/// </summary>
public sealed partial class EgypayOutboxWorker(EgypayManager manager, IOptions<EgypayOptions> options, ILogger<EgypayOutboxWorker> logger) : BackgroundService
{
    /// <summary>Run one round now (the worker's body; tests and commands can call it).</summary>
    public async Task RunOnceAsync(CancellationToken cancellation)
    {
        var scope = manager.Tenancy is null ? "" : " --all-tenants";
        foreach (var command in new[] { "egypay:outbox", "egypay:webhooks:retry" })
        {
            try
            {
                var result = await manager.RunCommandAsync(command + scope, manager.Bind().WithCancellation(cancellation));
                if (result.ExitCode != 0)
                {
                    RoundFailed(logger, command, result.Output.Trim());
                }
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                RoundError(logger, command, error);
            }
        }
    }

    /// <inheritdoc/>
    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        if (!options.Value.OutboxWorker || manager.Database is null)
        {
            return;
        }
        using var timer = new PeriodicTimer(options.Value.OutboxInterval);
        try
        {
            while (await timer.WaitForNextTickAsync(stoppingToken))
            {
                await RunOnceAsync(stoppingToken);
            }
        }
        catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
        {
            // Shutting down.
        }
    }

    [LoggerMessage(Level = LogLevel.Warning, Message = "{Command} left work undone: {Output}")]
    private static partial void RoundFailed(ILogger logger, string command, string output);

    [LoggerMessage(Level = LogLevel.Error, Message = "{Command} failed")]
    private static partial void RoundError(ILogger logger, string command, Exception error);
}
