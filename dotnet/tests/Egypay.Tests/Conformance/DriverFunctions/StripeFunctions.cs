using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The stripe driver's signature function for the vector runner.</summary>
public sealed class StripeFunctions : IHandlerSet
{
    /// <summary>A verification outcome named the way the signature suites do.</summary>
    public static string VerificationResult(Exception? error) => error switch
    {
        null => "verified",
        EgypayException { Code: ErrorCode.MissingSignature } => "missing_signature",
        EgypayException { Code: ErrorCode.InvalidSignature } => "invalid_signature",
        EgypayException { Code: ErrorCode.StaleCallback } => "stale",
        _ => "unexpected error: " + error.Message,
    };

    public void Register(HandlerRegistry r) => r.Add("signature.stripe", c =>
    {
        // Verify a Stripe-Signature header: {result, signed_at?}.
        var input = c.Input;
        var secrets = ((JsonArray)input["secrets"]!).Select(s => Json.AsString(s) ?? "").ToList();
        var header = Json.AsString(input["header"]);
        var now = long.Parse(Str(input, "now"), CultureInfo.InvariantCulture);
        var tolerance = ulong.Parse(Str(input, "tolerance"), CultureInfo.InvariantCulture);
        long signedAt = 0;
        Exception? error = null;
        try
        {
            signedAt = StripeGateway.VerifySignature("stripe", header, Bytes(input["payload_base64"]), secrets, now, tolerance);
        }
        catch (EgypayException e)
        {
            error = e;
        }
        var output = new JsonObject { ["result"] = VerificationResult(error) };
        if (error is null && c.Expected is JsonObject expected && expected.ContainsKey("signed_at"))
        {
            output["signed_at"] = signedAt.ToString(CultureInfo.InvariantCulture);
        }
        return output;
    });
}
