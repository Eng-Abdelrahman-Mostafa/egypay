using Microsoft.Extensions.Logging;

namespace Egypay.AspNetCore;

/// <summary>egypay's log lines through <see cref="ILogger"/> (category <c>Egypay</c>), attributes as scope state.</summary>
public sealed partial class LoggerAdapter(ILogger logger) : IEgypayLogger
{
    private void Write(LogLevel level, string message, IReadOnlyDictionary<string, object?>? attrs)
    {
        if (!logger.IsEnabled(level))
        {
            return;
        }
        using (attrs is { Count: > 0 } ? logger.BeginScope(attrs) : null)
        {
            Log(logger, level, message);
        }
    }

    [LoggerMessage(Message = "{Message}")]
    private static partial void Log(ILogger logger, LogLevel level, string message);

    /// <inheritdoc/>
    public void Debug(string message, IReadOnlyDictionary<string, object?>? attrs = null) => Write(LogLevel.Debug, message, attrs);

    /// <inheritdoc/>
    public void Info(string message, IReadOnlyDictionary<string, object?>? attrs = null) => Write(LogLevel.Information, message, attrs);

    /// <inheritdoc/>
    public void Warn(string message, IReadOnlyDictionary<string, object?>? attrs = null) => Write(LogLevel.Warning, message, attrs);

    /// <inheritdoc/>
    public void Error(string message, IReadOnlyDictionary<string, object?>? attrs = null) => Write(LogLevel.Error, message, attrs);
}
