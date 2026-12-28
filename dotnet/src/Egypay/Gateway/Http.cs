using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Db;

namespace Egypay.Gateway;

/// <summary>One request header.</summary>
public readonly record struct Header(string Name, string Value);

/// <summary>A request egypay sends to a provider.</summary>
public sealed class OutgoingRequest
{
    public required string Method { get; init; }
    public required string Url { get; init; }
    public IReadOnlyList<Header> Headers { get; init; } = [];
    public byte[]? Body { get; init; }
    public string ContentType { get; init; } = "";
    public TimeSpan Timeout { get; init; } = TimeSpan.FromSeconds(30);
}

/// <summary>What the transport got back.</summary>
public sealed record TransportResponse(int Status, byte[] Body);

/// <summary>A request that got no answer: refused, DNS, timeout, reset.</summary>
#pragma warning disable CA1032
public sealed class TransportException : Exception
#pragma warning restore CA1032
{
    public TransportException(string message, bool timeout = false, bool connected = false, Exception? inner = null)
        : base(message, inner)
    {
        Timeout = timeout;
        Connected = connected;
    }

    /// <summary>The request timed out.</summary>
    public bool Timeout { get; }

    /// <summary>The connection was established, so the provider may have acted.</summary>
    public bool Connected { get; }
}

/// <summary>Sends provider requests. Replace it in tests (see <c>Egypay.Testing.FakeTransport</c>).</summary>
public interface ITransport
{
    Task<TransportResponse> SendAsync(Ctx ctx, OutgoingRequest request);
}

/// <summary>The default transport: <see cref="HttpClient"/>, with a timeout per request.</summary>
public sealed class HttpClientTransport : ITransport
{
    private static readonly Lazy<HttpClient> Shared = new(() =>
    {
#pragma warning disable CA2000 // the shared client owns its handler for the life of the process
        var handler = new SocketsHttpHandler
        {
            PooledConnectionLifetime = TimeSpan.FromMinutes(5),
            ConnectTimeout = TimeSpan.FromSeconds(10),
            AutomaticDecompression = System.Net.DecompressionMethods.All,
        };
#pragma warning restore CA2000
        return new HttpClient(handler) { Timeout = System.Threading.Timeout.InfiniteTimeSpan };
    });

    private readonly HttpClient _client;
    private readonly string _userAgent;

    /// <summary>A transport over a shared <see cref="HttpClient"/> (or the one given, e.g. from IHttpClientFactory).</summary>
    public HttpClientTransport(HttpClient? client = null, string userAgent = "egypay-dotnet/" + EgypayInfo.Version)
    {
        _client = client ?? Shared.Value;
        _userAgent = userAgent;
    }

    public async Task<TransportResponse> SendAsync(Ctx ctx, OutgoingRequest request)
    {
        using var message = new HttpRequestMessage(new HttpMethod(request.Method), new Uri(request.Url));
        message.Headers.TryAddWithoutValidation("User-Agent", _userAgent);
        foreach (var h in request.Headers)
        {
            message.Headers.TryAddWithoutValidation(h.Name, h.Value);
        }
        if (request.Body is not null)
        {
            message.Content = new ByteArrayContent(request.Body);
            if (request.ContentType.Length > 0)
            {
                message.Content.Headers.ContentType = MediaTypeHeaderValue.Parse(request.ContentType);
            }
        }
        using var timeout = new CancellationTokenSource(request.Timeout);
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(timeout.Token, ctx.Cancellation);
        try
        {
            using var res = await _client.SendAsync(message, HttpCompletionOption.ResponseContentRead, linked.Token).ConfigureAwait(false);
            var body = await res.Content.ReadAsByteArrayAsync(linked.Token).ConfigureAwait(false);
            return new TransportResponse((int)res.StatusCode, body);
        }
        catch (OperationCanceledException) when (ctx.Cancellation.IsCancellationRequested)
        {
            // The caller gave up: the request may have reached the provider.
            throw new TransportException("the call was cancelled", timeout: false, connected: true);
        }
        catch (OperationCanceledException error)
        {
            throw new TransportException("operation timed out", timeout: true, connected: true, error);
        }
        catch (HttpRequestException error)
        {
            throw new TransportException(error.Message, timeout: false, connected: !NeverConnected(error), error);
        }
    }

    private static bool NeverConnected(HttpRequestException error)
    {
        switch (error.HttpRequestError)
        {
            case HttpRequestError.NameResolutionError:
            case HttpRequestError.ConnectionError when error.InnerException is SocketException:
            case HttpRequestError.SecureConnectionError:
                return true;
        }
        for (Exception? e = error.InnerException; e is not null; e = e.InnerException)
        {
            if (e is SocketException s)
            {
                return s.SocketErrorCode is SocketError.ConnectionRefused or SocketError.HostNotFound or SocketError.HostUnreachable
                    or SocketError.NetworkUnreachable or SocketError.AddressNotAvailable or SocketError.TryAgain or SocketError.NoData;
            }
        }
        return false;
    }
}

/// <summary>A provider's answer, decoded as JSON when it is JSON.</summary>
public sealed class ProviderResponse
{
    public required int Status { get; init; }

    /// <summary>The JSON body (a JSON string with the text when the body isn't JSON).</summary>
    public JsonNode? Body { get; init; }

    /// <summary>Whether the body was JSON.</summary>
    public bool IsJson { get; init; }
    public required string Text { get; init; }

    public bool Successful => Status is >= 200 and < 300;
}

/// <summary>Pulls a provider's error code and message out of a refusal.</summary>
public delegate (string Code, string Message) ErrorExtractor(JsonNode? body);

/// <summary>
/// A driver's HTTP client: refuses calls inside a database transaction (R52), retries read-only
/// calls on outages (R42), redacts the driver's secrets from errors.
/// </summary>
public sealed class ProviderHttp
{
    private static ITransport _defaultTransport = new HttpClientTransport();
    private readonly DriverConfig _config;

    public ProviderHttp(DriverConfig config)
    {
        _config = config;
        Driver = config.Name;
    }

    public string Driver { get; }

    /// <summary>Replace the transport used when a call's ctx names none.</summary>
    public static void SetDefaultTransport(ITransport transport) => _defaultTransport = transport;

    /// <summary>A redacted copy of a payload.</summary>
    public JsonNode? Redact(JsonNode? value) => Gateway.Redact.Value(value, _config.SecretValues());

    public Task<ProviderResponse> PostJsonAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, JsonNode? body) =>
        SendAsync(ctx, "POST", url, headers, Json.EncodeBytes(body), "application/json", false);

    public Task<ProviderResponse> PostJsonReadOnlyAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, JsonNode? body) =>
        SendAsync(ctx, "POST", url, headers, Json.EncodeBytes(body), "application/json", true);

    public Task<ProviderResponse> PostRawJsonAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, string body, bool readOnly) =>
        SendAsync(ctx, "POST", url, headers, Encoding.UTF8.GetBytes(body), "application/json", readOnly);

    public Task<ProviderResponse> PutJsonAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, JsonNode? body) =>
        SendAsync(ctx, "PUT", url, headers, Json.EncodeBytes(body), "application/json", false);

    public Task<ProviderResponse> PostFormAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, IEnumerable<QueryPair> form) =>
        SendAsync(ctx, "POST", url, headers, Encoding.UTF8.GetBytes(Form.Encode(form)), "application/x-www-form-urlencoded", false);

    public Task<ProviderResponse> GetAsync(Ctx ctx, string url, IReadOnlyList<Header> headers, IReadOnlyList<QueryPair>? query = null)
    {
        if (query is { Count: > 0 })
        {
            url += (url.Contains('?', StringComparison.Ordinal) ? "&" : "?") + Form.Encode(query);
        }
        return SendAsync(ctx, "GET", url, headers, null, "", true);
    }

    public async Task<ProviderResponse> SendAsync(
        Ctx ctx, string method, string url, IReadOnlyList<Header> headers, byte[]? body, string contentType, bool readOnly)
    {
        if (TransactionContext.InTransaction)
        {
            throw Errors.Framework($"`{Driver}`: a provider call was made inside a database transaction; call the provider outside it");
        }
        var timeout = ctx.HttpTimeout is { } t && t > TimeSpan.Zero ? t : TimeSpan.FromSeconds(30);
        var allHeaders = new List<Header>(headers.Count + 1) { new("Accept", "application/json") };
        allHeaders.AddRange(headers);
        var request = new OutgoingRequest
        {
            Method = method,
            Url = url,
            Headers = allHeaders,
            Body = body,
            ContentType = contentType,
            Timeout = timeout,
        };
        var transport = ctx.Transport ?? _defaultTransport;
        var secrets = _config.SecretValues();
        var attempts = readOnly ? 4 : 1;
        var wait = TimeSpan.FromMilliseconds(200);
        EgypayException? lastErr = null;
        for (var attempt = 0; attempt < attempts; attempt++)
        {
            if (attempt > 0 && !ctx.NoRetryWaits)
            {
                try
                {
                    await Task.Delay(wait, ctx.Cancellation).ConfigureAwait(false);
                }
                catch (OperationCanceledException error)
                {
                    throw Errors.Http(Driver, error.Message, true, true);
                }
                wait *= 2;
            }
            TransportResponse res;
            try
            {
                res = await transport.SendAsync(ctx, request).ConfigureAwait(false);
            }
            catch (TransportException te)
            {
                lastErr = Errors.Http(Driver, Gateway.Redact.Text(te.Message, secrets), te.Timeout, te.Connected);
                continue;
            }
            catch (EgypayException)
            {
                throw;
            }
            catch (Exception error)
            {
                lastErr = Errors.Http(Driver, Gateway.Redact.Text(error.Message, secrets), false, true);
                continue;
            }
            var output = Convert(res);
            if (readOnly && output.Status >= 500 && attempt + 1 < attempts)
            {
                lastErr = null;
                continue;
            }
            return output;
        }
        throw lastErr ?? Errors.Http(Driver, "no answer", false, true);
    }

    /// <summary>The response when it is 2xx, else a provider error.</summary>
    public ProviderResponse Ensure(ProviderResponse response, ErrorExtractor? extract = null) =>
        response.Successful ? response : throw ProviderError(response, extract);

    /// <summary>A provider error for a refusal.</summary>
    public EgypayException ProviderError(ProviderResponse response, ErrorExtractor? extract = null)
    {
        var code = "";
        var message = "";
        if (extract is not null)
        {
            (code, message) = extract(response.Body);
        }
        if (message.Length == 0)
        {
            var runes = response.Text.EnumerateRunes().Take(300).Select(r => r.ToString());
            message = string.Concat(runes);
            if (message.Length == 0)
            {
                message = $"HTTP {response.Status}";
            }
        }
        return Errors.Provider(Driver, response.Status, code, Gateway.Redact.Text(message, _config.SecretValues()));
    }

    private static ProviderResponse Convert(TransportResponse res)
    {
        var text = Encoding.UTF8.GetString(res.Body);
        if (Json.TryDecode(res.Body, out var body))
        {
            return new ProviderResponse { Status = res.Status, Body = body, IsJson = true, Text = text };
        }
        return new ProviderResponse { Status = res.Status, Body = JsonValue.Create(text), IsJson = false, Text = text };
    }
}
