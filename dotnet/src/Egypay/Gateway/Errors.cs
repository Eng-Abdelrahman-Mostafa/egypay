namespace Egypay.Gateway;

/// <summary>The operations a driver may or may not support (the wire names).</summary>
public static class Operation
{
    public const string Checkout = "checkout";
    public const string Inquire = "inquire";
    public const string Refund = "refund";
    public const string Void = "void";
    public const string Capture = "capture";
    public const string Cancel = "cancel";
    public const string Webhook = "webhook";
    public const string Return = "return";
    public const string ChargeSavedCard = "charge_saved_card";
    public const string Payout = "payout";
    public const string Complete = "complete";
}

/// <summary>The closed error codes (spec/behaviour/errors.md).</summary>
public enum ErrorCode
{
    UnknownDriver,
    NotConfigured,
    InvalidRequest,
    Unsupported,
    Provider,
    Http,
    CircuitOpen,
    Unavailable,
    Decode,
    MissingSignature,
    InvalidSignature,
    StaleCallback,
    NotFound,
    IdempotencyConflict,
    RefundExceedsPaid,
    InvalidState,
    Config,
    Fx,
    NotAllowed,
    NoGateway,
    Framework,
    Database,
}

/// <summary>The wire names of the error codes.</summary>
public static class ErrorCodes
{
    /// <summary>The code as written in vectors and stored rows (<c>fx</c> without its sub-code).</summary>
    public static string Wire(this ErrorCode code) => code switch
    {
        ErrorCode.UnknownDriver => "unknown_driver",
        ErrorCode.NotConfigured => "not_configured",
        ErrorCode.InvalidRequest => "invalid_request",
        ErrorCode.Unsupported => "unsupported",
        ErrorCode.Provider => "provider",
        ErrorCode.Http => "http",
        ErrorCode.CircuitOpen => "circuit_open",
        ErrorCode.Unavailable => "unavailable",
        ErrorCode.Decode => "decode",
        ErrorCode.MissingSignature => "missing_signature",
        ErrorCode.InvalidSignature => "invalid_signature",
        ErrorCode.StaleCallback => "stale_callback",
        ErrorCode.NotFound => "not_found",
        ErrorCode.IdempotencyConflict => "idempotency_conflict",
        ErrorCode.RefundExceedsPaid => "refund_exceeds_paid",
        ErrorCode.InvalidState => "invalid_state",
        ErrorCode.Config => "config",
        ErrorCode.Fx => "fx",
        ErrorCode.NotAllowed => "not_allowed",
        ErrorCode.NoGateway => "no_gateway",
        ErrorCode.Framework => "framework",
        ErrorCode.Database => "database",
        _ => "framework",
    };

    /// <summary>Parse a wire name (<c>fx:...</c> is <see cref="ErrorCode.Fx"/>).</summary>
    public static ErrorCode? Parse(string wire)
    {
        if (wire.StartsWith("fx:", StringComparison.Ordinal) || wire == "fx")
        {
            return ErrorCode.Fx;
        }
        foreach (var code in Enum.GetValues<ErrorCode>())
        {
            if (code.Wire() == wire)
            {
                return code;
            }
        }
        return null;
    }
}

/// <summary>Every error egypay surfaces: one closed code plus the details that code carries.</summary>
#pragma warning disable CA1032 // the fields are required; there is no message-only constructor
public sealed class EgypayException : Exception
#pragma warning restore CA1032
{
    private static readonly int[] InDoubt4xx = [408, 409, 425, 429];

    public EgypayException(ErrorCode code, string? message = null, Exception? inner = null)
        : base(null, inner)
    {
        Code = code;
        Detail = message ?? string.Empty;
    }

    public ErrorCode Code { get; }
    public string Driver { get; init; } = string.Empty;
    public string Detail { get; init; }
    public string Missing { get; init; } = string.Empty;
    public string OperationName { get; init; } = string.Empty;

    /// <summary>The provider's HTTP status (0 when unknown).</summary>
    public int Status { get; init; }
    public string ProviderCode { get; init; } = string.Empty;
    public bool Timeout { get; init; }
    public bool Connected { get; init; }
    public string FxCode { get; init; } = string.Empty;
    public string Reference { get; init; } = string.Empty;
    public string State { get; init; } = string.Empty;
    public string Action { get; init; } = string.Empty;
    public string Requested { get; init; } = string.Empty;
    public string Refundable { get; init; } = string.Empty;
    public bool Retryable { get; init; }

    public override string Message => Code switch
    {
        ErrorCode.UnknownDriver => $"payment driver `{Driver}` is not registered",
        ErrorCode.NotConfigured => $"payment driver `{Driver}` is not configured: `{Missing}` is missing",
        ErrorCode.InvalidRequest => "invalid payment request: " + Detail,
        ErrorCode.Unsupported => $"payment driver `{Driver}` does not support `{OperationName}`",
        ErrorCode.Provider => $"payment provider `{Driver}` refused the request{(ProviderCode.Length > 0 ? $" ({ProviderCode})" : "")}: {Detail}",
        ErrorCode.Http => $"payment provider `{Driver}` could not be reached: {Detail}",
        ErrorCode.CircuitOpen => $"payment driver `{Driver}` is temporarily unavailable (circuit open)",
        ErrorCode.Unavailable => $"payment driver `{Driver}` is not available: {Detail}",
        ErrorCode.Decode => $"unexpected response from `{Driver}`: {Detail}",
        ErrorCode.MissingSignature => $"the `{Driver}` callback is not signed",
        ErrorCode.InvalidSignature => $"the `{Driver}` callback signature is invalid",
        ErrorCode.StaleCallback => $"the `{Driver}` callback is too old or from the future",
        ErrorCode.NotFound => $"payment `{Reference}` was not found",
        ErrorCode.IdempotencyConflict => $"idempotency key `{Detail}` was already used for a different request",
        ErrorCode.RefundExceedsPaid => $"cannot refund {Requested}: only {Refundable} is refundable",
        ErrorCode.InvalidState => $"payment `{Reference}` is {State} and cannot be {Action}",
        ErrorCode.Config => "egypay is misconfigured: " + Detail,
        ErrorCode.Fx => "currency conversion failed: " + FxCode,
        ErrorCode.NotAllowed => $"`{Driver}` is not allowed for this payment by the routing rules{(Detail.Length > 0 ? $" ({Detail})" : "")}",
        ErrorCode.NoGateway => "no gateway can take this payment under the routing rules",
        _ => Detail,
    };

    /// <summary>The code as written in vectors and stored rows (<c>fx:&lt;code&gt;</c> for conversions).</summary>
    public string CodeString => Code == ErrorCode.Fx ? "fx:" + FxCode : Code.Wire();

    /// <summary>The provider may have acted: the attempt stays open and is inquired, never retried elsewhere.</summary>
    public bool IsAmbiguous => Code switch
    {
        ErrorCode.Http => Connected || Timeout,
        ErrorCode.Decode => true,
        ErrorCode.Provider => Status != 0 && (Status >= 500 || InDoubt4xx.Contains(Status)),
        _ => false,
    };

    /// <summary>The attempt certainly did nothing at the provider: the next gateway may be tried.</summary>
    public bool AllowsFailover => Code switch
    {
        ErrorCode.UnknownDriver or ErrorCode.NotConfigured or ErrorCode.Unsupported or ErrorCode.InvalidRequest
            or ErrorCode.CircuitOpen or ErrorCode.Fx or ErrorCode.Unavailable => true,
        ErrorCode.Http => !Connected && !Timeout,
        ErrorCode.Provider => Status >= 400 && Status < 500 && !InDoubt4xx.Contains(Status),
        _ => false,
    };

    /// <summary>Counts toward the circuit breaker.</summary>
    public bool IsOutage => Code switch
    {
        ErrorCode.Http => true,
        ErrorCode.Provider => Status >= 500,
        _ => false,
    };

    public bool IsSignatureFailure =>
        Code is ErrorCode.MissingSignature or ErrorCode.InvalidSignature or ErrorCode.StaleCallback;

    /// <summary>The HTTP status a webhook delivery that failed with this error is answered with.</summary>
    public int WebhookStatus => Code switch
    {
        ErrorCode.UnknownDriver or ErrorCode.NotFound => 404,
        ErrorCode.MissingSignature or ErrorCode.InvalidSignature or ErrorCode.StaleCallback or ErrorCode.NotConfigured => 401,
        ErrorCode.InvalidRequest or ErrorCode.Decode or ErrorCode.Unsupported or ErrorCode.Unavailable => 400,
        ErrorCode.CircuitOpen or ErrorCode.Http => 503,
        ErrorCode.Fx or ErrorCode.NoGateway => 422,
        ErrorCode.NotAllowed => 403,
        ErrorCode.IdempotencyConflict or ErrorCode.InvalidState => 409,
        _ => 500,
    };

    /// <summary>Same as <see cref="WebhookStatus"/>: the HTTP status for this error.</summary>
    public int StatusCode => WebhookStatus;

    /// <summary>Any exception as an egypay error (foreign errors become <c>framework</c>).</summary>
    public static EgypayException From(Exception error) => error switch
    {
        EgypayException e => e,
        AggregateException { InnerExceptions.Count: 1 } a => From(a.InnerExceptions[0]),
        _ => new EgypayException(ErrorCode.Framework, error.Message, error),
    };
}

/// <summary>Constructors of the egypay errors.</summary>
public static class Errors
{
    public static EgypayException UnknownDriver(string driver) => new(ErrorCode.UnknownDriver) { Driver = driver };
    public static EgypayException NotConfigured(string driver, string missing) => new(ErrorCode.NotConfigured) { Driver = driver, Missing = missing };
    public static EgypayException InvalidRequest(string message) => new(ErrorCode.InvalidRequest, message);
    public static EgypayException Unsupported(string driver, string operation) => new(ErrorCode.Unsupported) { Driver = driver, OperationName = operation };
    public static EgypayException Provider(string driver, int status, string providerCode, string message) =>
        new(ErrorCode.Provider, message) { Driver = driver, Status = status, ProviderCode = providerCode };
    public static EgypayException Http(string driver, string message, bool timeout, bool connected) =>
        new(ErrorCode.Http, message) { Driver = driver, Timeout = timeout, Connected = connected };
    public static EgypayException ConnectionRefused(string driver) => Http(driver, "connection refused", false, false);
    public static EgypayException TimedOut(string driver) => Http(driver, "operation timed out", true, true);
    public static EgypayException CircuitOpen(string driver) => new(ErrorCode.CircuitOpen) { Driver = driver };
    public static EgypayException Unavailable(string driver, string reason) => new(ErrorCode.Unavailable, reason) { Driver = driver };
    public static EgypayException Decode(string driver, string message) => new(ErrorCode.Decode, message) { Driver = driver };
    public static EgypayException MissingSignature(string driver) => new(ErrorCode.MissingSignature) { Driver = driver };
    public static EgypayException InvalidSignature(string driver) => new(ErrorCode.InvalidSignature) { Driver = driver };
    public static EgypayException StaleCallback(string driver) => new(ErrorCode.StaleCallback) { Driver = driver };
    public static EgypayException NotFound(string reference) => new(ErrorCode.NotFound) { Reference = reference };
    public static EgypayException IdempotencyConflict(string key) => new(ErrorCode.IdempotencyConflict, key);
    public static EgypayException RefundExceedsPaid(string requested, string refundable) =>
        new(ErrorCode.RefundExceedsPaid) { Requested = requested, Refundable = refundable };
    public static EgypayException InvalidState(string reference, string status, string action) =>
        new(ErrorCode.InvalidState) { Reference = reference, State = status, Action = action };
    public static EgypayException Config(string message) => new(ErrorCode.Config, message);
    public static EgypayException Fx(string fxCode) => new(ErrorCode.Fx) { FxCode = fxCode };
    public static EgypayException NotAllowed(string gateway, string reason) => new(ErrorCode.NotAllowed, reason) { Driver = gateway };
    public static EgypayException NoGateway() => new(ErrorCode.NoGateway);
    public static EgypayException Framework(string message, Exception? cause = null) => new(ErrorCode.Framework, message, cause);
    public static EgypayException Database(Exception cause, bool retryable) =>
        new(ErrorCode.Database, cause.Message, cause) { Retryable = retryable };

    /// <summary>The code of any exception (null for none).</summary>
    public static ErrorCode? CodeOf(Exception? error) => error is null ? null : EgypayException.From(error).Code;

    /// <summary>Whether an exception is an egypay error with this code.</summary>
    public static bool Is(Exception? error, ErrorCode code) => error is EgypayException e && e.Code == code;
}
