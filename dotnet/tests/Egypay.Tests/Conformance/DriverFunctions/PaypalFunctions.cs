using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.DriverFunctions;

/// <summary>The paypal driver's signature functions for the vector runner.</summary>
public sealed class PaypalFunctions : IHandlerSet
{
    public void Register(HandlerRegistry r)
    {
        // Verifies a delivery's transmission: {result, fetched, message?}.
        r.Add("signature.paypal", async (ctx, c) =>
        {
            var input = c.Input;
            var keys = new RecordingKeys(File.ReadAllBytes(Path.Combine(Repo, Str(input, "certificate"))));
            var webhookId = Str(input, "webhook_id");
            var config = new DriverConfig("paypal").Option("webhook_id", webhookId);
            if (OptStr(input, "mode") == "live")
            {
                config.Mode = Mode.Live;
            }
            if (Json.IsTrue(input["accept_simulator"]))
            {
                config.Option("accept_simulator", "true");
            }
            var body = Bytes(input["body_base64"]);
            var request = IncomingRequest.Post(body);
            var headers = StringMap(input, "headers");
            foreach (var (name, value) in headers)
            {
                request.WithHeader(name, value);
            }
            var now = long.Parse(Str(input, "now"), CultureInfo.InvariantCulture);
            Exception? error = null;
            try
            {
                await PaypalGateway.VerifyTransmissionAsync(ctx, config, request, keys, now);
            }
            catch (EgypayException e)
            {
                error = e;
            }
            var output = new JsonObject
            {
                ["result"] = StripeFunctions.VerificationResult(error),
                ["fetched"] = keys.Fetched.Count > 0,
            };
            if (c.Expected is JsonObject expected && expected.ContainsKey("message"))
            {
                output["message"] = PaypalGateway.SignedMessage(
                    headers.GetValueOrDefault("paypal-transmission-id", ""),
                    headers.GetValueOrDefault("paypal-transmission-time", ""),
                    webhookId,
                    body);
            }
            return output;
        });
        // The CRC-32 of a body: {crc32}.
        r.Add("signature.paypal_crc32", c => new JsonObject
        {
            ["crc32"] = PaypalGateway.Crc32Of(Bytes(c.Input["body"])).ToString(CultureInfo.InvariantCulture),
        });
    }

    /// <summary>Serves one certificate for any URL and records what was fetched.</summary>
    private sealed class RecordingKeys(byte[] certificate) : IKeyStore
    {
        public List<string> Fetched { get; } = [];

        public Task<byte[]> FetchAsync(Ctx ctx, string driver, string url)
        {
            Fetched.Add(url);
            return Task.FromResult(certificate);
        }
    }
}
