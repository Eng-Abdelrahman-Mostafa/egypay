using System.Collections.Concurrent;

namespace Egypay.Gateway;

/// <summary>Fetches verification keys (PayPal's signing certificate) by URL (R72).</summary>
public interface IKeyStore
{
    Task<byte[]> FetchAsync(Ctx ctx, string driver, string url);
}

/// <summary>Keys known in advance (tests).</summary>
public sealed class StaticKeyStore : IKeyStore
{
    private readonly ConcurrentDictionary<string, byte[]> _keys = new(StringComparer.Ordinal);

    public StaticKeyStore Set(string url, byte[] bytes)
    {
        _keys[url] = bytes;
        return this;
    }

    public Task<byte[]> FetchAsync(Ctx ctx, string driver, string url) =>
        _keys.TryGetValue(url, out var b)
            ? Task.FromResult(b)
            : Task.FromException<byte[]>(Errors.Http(driver, "no key for " + url, false, false));
}

/// <summary>
/// Fetches keys over HTTPS only, caches them (24 h), limits fetches (10 a minute) and sizes
/// (64 KiB), and never follows redirects.
/// </summary>
public sealed class HttpKeyStore : IKeyStore, IDisposable
{
    private readonly ConcurrentDictionary<string, (DateTimeOffset At, byte[] Bytes)> _cache = new(StringComparer.Ordinal);
    private readonly List<DateTimeOffset> _fetches = [];
    private readonly HttpClient _client;
    private readonly TimeSpan _ttl;
    private readonly int _perMinute;

    public HttpKeyStore(TimeSpan? ttl = null, int perMinute = 10, TimeSpan? timeout = null)
    {
        _ttl = ttl ?? TimeSpan.FromHours(24);
        _perMinute = perMinute;
#pragma warning disable CA2000 // the client owns the handler
        _client = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false }) { Timeout = timeout ?? TimeSpan.FromSeconds(10) };
#pragma warning restore CA2000
    }

    public async Task<byte[]> FetchAsync(Ctx ctx, string driver, string url)
    {
        EgypayException Unavailable(string message) => Errors.Http(driver, message, false, false);
        var now = DateTimeOffset.UtcNow;
        if (_cache.TryGetValue(url, out var cached) && now - cached.At < _ttl)
        {
            return cached.Bytes;
        }
        if (!url.StartsWith("https://", StringComparison.Ordinal))
        {
            throw Unavailable("key URLs must be https");
        }
        lock (_fetches)
        {
            _fetches.RemoveAll(at => now - at >= TimeSpan.FromMinutes(1));
            if (_fetches.Count >= _perMinute)
            {
                throw Unavailable("too many key fetches; retry later");
            }
            _fetches.Add(now);
        }
        HttpResponseMessage res;
        try
        {
            res = await _client.GetAsync(new Uri(url), ctx.Cancellation).ConfigureAwait(false);
        }
        catch (Exception error) when (error is HttpRequestException or TaskCanceledException)
        {
            throw Unavailable("fetching the signing certificate failed: " + error.Message);
        }
        using (res)
        {
            var status = (int)res.StatusCode;
            if (status < 200 || status >= 300)
            {
                throw Unavailable($"fetching the signing certificate answered {status}");
            }
            var bytes = await res.Content.ReadAsByteArrayAsync(ctx.Cancellation).ConfigureAwait(false);
            if (bytes.Length > 64 * 1024)
            {
                throw Unavailable("the signing certificate is too large");
            }
            _cache[url] = (now, bytes);
            return bytes;
        }
    }

    public void Dispose() => _client.Dispose();
}
