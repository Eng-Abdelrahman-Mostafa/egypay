using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Gateway;

namespace Egypay.Tests.Conformance;

/// <summary>The canned-provider transport the driver vectors run against.</summary>
public sealed class VectorTransport : ITransport
{
    private readonly List<(Regex Pattern, int Status, byte[] Body, TransportException? Fail)> _responses = [];
    private readonly object _lock = new();

    public List<OutgoingRequest> Sent { get; } = [];

    /// <summary><c>*</c> matches any run of characters; everything else literally.</summary>
    public static Regex Pattern(string text) =>
        new("^" + string.Join(".*", text.Split('*').Select(Regex.Escape)) + "$", RegexOptions.Singleline);

    public static VectorTransport FromVector(JsonNode? responses)
    {
        var f = new VectorTransport();
        foreach (var item in responses as JsonArray ?? [])
        {
            var r = (JsonObject)item!;
            byte[] body;
            if (Json.AsString(r["fixture"]) is { } fixture)
            {
                body = Json.EncodeBytes(Json.Decode(File.ReadAllBytes(Path.Combine(Vectors.Spec, "fixtures", fixture))));
            }
            else
            {
                body = Json.EncodeBytes(r["json"]);
            }
            var status = Json.AsString(r["status"]) is { } s ? int.Parse(s, System.Globalization.CultureInfo.InvariantCulture) : 200;
            f.Respond(Vectors.Str(r, "pattern"), status, body);
        }
        return f;
    }

    public VectorTransport Respond(string pattern, int status, byte[] body)
    {
        _responses.Add((Pattern(pattern), status, body, null));
        return this;
    }

    public VectorTransport Fail(string pattern, TransportException error)
    {
        _responses.Add((Pattern(pattern), 0, [], error));
        return this;
    }

    public Task<TransportResponse> SendAsync(Ctx ctx, OutgoingRequest request)
    {
        lock (_lock)
        {
            Sent.Add(request);
        }
        foreach (var r in _responses)
        {
            if (r.Pattern.IsMatch(request.Url))
            {
                if (r.Fail is not null)
                {
                    throw r.Fail;
                }
                return Task.FromResult(new TransportResponse(r.Status, r.Body));
            }
        }
        throw new TransportException($"stray request to {request.Url} (no fake answers it)");
    }

    private static readonly string[] ClientHeaders = ["user-agent", "content-length", "accept-encoding", "host"];

    /// <summary>A sent request in vector form.</summary>
    public static JsonObject SentJson(OutgoingRequest r)
    {
        var headers = new JsonObject();
        foreach (var h in r.Headers)
        {
            var name = h.Name.ToLowerInvariant();
            if (!ClientHeaders.Contains(name))
            {
                headers[name] = h.Value;
            }
        }
        if (r.ContentType.Length > 0)
        {
            headers["content-type"] = r.ContentType;
        }
        var output = new JsonObject { ["method"] = r.Method, ["url"] = r.Url, ["headers"] = headers };
        if (r.Body is { Length: > 0 } body)
        {
            var ct = r.ContentType;
            if (Json.TryDecode(body, out var json) && ct.Contains("json", StringComparison.Ordinal))
            {
                output["body"] = new JsonObject { ["json"] = json };
            }
            else if (ct.Contains("x-www-form-urlencoded", StringComparison.Ordinal))
            {
                output["body"] = new JsonObject
                {
                    ["form"] = Json.Array(Form.Parse(Encoding.UTF8.GetString(body)).Select(p => (JsonNode?)Json.StringArray([p.Name, p.Value]))),
                };
            }
            else
            {
                output["body"] = Vectors.BytesJson(body);
            }
        }
        return output;
    }
}
