using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Http;

/// <summary>An HTTP request to egypay's routes.</summary>
public sealed class HttpRequest
{
    public HttpRequest(string method, string url, byte[]? body = null)
    {
        Method = method;
        Url = url;
        Body = body ?? [];
    }

    public string Method { get; set; }

    /// <summary>The path with its query (<c>/egypay/webhooks/fake?x=1</c>).</summary>
    public string Url { get; set; }

    /// <summary>Header values by name (any case).</summary>
    public Dictionary<string, string> Headers { get; } = new(StringComparer.OrdinalIgnoreCase);

    public byte[] Body { get; set; }

    public HttpRequest WithHeader(string name, string value)
    {
        Headers[name] = value;
        return this;
    }

    public static HttpRequest Post(string url, string body) => new("POST", url, Encoding.UTF8.GetBytes(body));

    public static HttpRequest Get(string url) => new("GET", url);
}

/// <summary>An HTTP response from egypay's routes.</summary>
public sealed record HttpResponse(int Status, IReadOnlyDictionary<string, string> Headers, string Body)
{
    /// <summary>A header by lower-cased name (null when absent).</summary>
    public string? Header(string name) => Headers.TryGetValue(name.ToLowerInvariant(), out var v) ? v : null;
}

/// <summary>The paths egypay's routes take.</summary>
public sealed record RoutePath(string Method, string Path);

/// <summary>Serves the routing admin routes (/{prefix}/routing/...): args are the path segments after <c>routing</c>.</summary>
public delegate Task<HttpResponse> RoutingAdminServer(EgypayManager manager, HttpRequest request, IReadOnlyList<string> args, Ctx ctx);

/// <summary>
/// egypay's HTTP routes under /{prefix}: webhooks, the shared callback, the return page and (when
/// enabled) the status lookup. They take the raw body: webhooks need the exact bytes the provider
/// signed. Framework-free: the ASP.NET Core package maps its requests onto <see cref="ServeAsync"/>.
/// </summary>
public static class Routes
{
    /// <summary>The largest webhook or return body egypay reads.</summary>
    public const int MaxBody = 1 << 20;

    private static RoutingAdminServer? _routingAdmin;

    /// <summary>Plug in the routing admin routes (the routing admin slice registers them).</summary>
    public static void RegisterRoutingAdmin(RoutingAdminServer? server) => _routingAdmin = server;

    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    /// <summary>A JSON response.</summary>
    public static HttpResponse RespondJson(int status, string body) =>
        new(status, new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = "application/json", ["cache-control"] = "no-store" }, body);

    /// <summary>A JSON error response: {"error": message}.</summary>
    public static HttpResponse JsonError(int status, string message) => RespondJson(status, Json.Encode(new JsonObject { ["error"] = message }));

    private static int StatusOf(Exception error) => error is EgypayException e ? e.WebhookStatus : 500;

    private static string Unescape(string s)
    {
        try
        {
            return Uri.UnescapeDataString(s);
        }
        catch (UriFormatException)
        {
            return s;
        }
    }

    /// <summary>The paths egypay's routes take, for frameworks that register each one (<c>{tenant?}</c> optional).</summary>
    public static List<RoutePath> Paths(EgypayManager manager)
    {
        var prefix = "/" + manager.Config.Prefix.Trim('/');
        return
        [
            new("*", prefix + "/webhooks/{driver}/{tenant?}"),
            new("*", prefix + "/callback/{tenant?}"),
            new("*", prefix + "/return/{driver}/{tenant?}"),
            new("GET", prefix + "/transactions/{reference}/{tenant?}"),
        ];
    }

    private static (string Path, string Query) SplitUrl(string url)
    {
        var at = url.IndexOf('?', StringComparison.Ordinal);
        return at < 0 ? (url, "") : (url[..at], url[(at + 1)..]);
    }

    /// <summary>Serve egypay's routes (paths under /{prefix}/).</summary>
    public static async Task<HttpResponse> ServeAsync(EgypayManager manager, HttpRequest r, Ctx? ctx = null)
    {
        ctx = manager.Bind(ctx);
        var prefix = "/" + manager.Config.Prefix.Trim('/') + "/";
        var (path, _) = SplitUrl(r.Url);
        if (!path.StartsWith(prefix, StringComparison.Ordinal))
        {
            return JsonError(404, "not found");
        }
        var segments = path[prefix.Length..].Trim('/').Split('/').Select(Unescape).ToList();
        var kind = segments[0];
        var args = segments.Skip(1).ToList();
        if (kind == "routing")
        {
            return _routingAdmin is { } admin ? await admin(manager, r, args, ctx) : JsonError(404, "not found");
        }
        var need = kind == "callback" ? 0 : 1;
        if (args.Count < need || args.Count > need + 1 || (need == 1 && args[0].Length == 0))
        {
            return JsonError(404, "not found");
        }
        var tenant = args.Count == need + 1 ? args[need] : "";
        var (entered, error) = await EnterAsync(manager, ctx, tenant);
        if (error is not null)
        {
            return error;
        }
        var (tctx, payments) = entered!.Value;
        switch (kind)
        {
            case "webhooks":
            case "callback":
                {
                    var request = Incoming(r);
                    var response = kind == "callback"
                        ? await payments.HandleAnyWebhookAsync(request, tctx)
                        : await payments.HandleWebhookAsync(args[0], request, tctx);
                    return new HttpResponse(response.Status,
                        new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = response.ContentType, ["cache-control"] = "no-store" },
                        response.Body);
                }
            case "return":
                {
                    var method = r.Method.ToUpperInvariant();
                    if (method is not "GET" and not "POST")
                    {
                        return JsonError(405, "method not allowed");
                    }
                    string target;
                    try
                    {
                        target = await ResolveReturnAsync(payments, args[0], Incoming(r), tctx);
                    }
                    catch (Exception failure)
                    {
                        return JsonError(StatusOf(failure), "return could not be handled");
                    }
                    return new HttpResponse(303,
                        new Dictionary<string, string>(StringComparer.Ordinal) { ["location"] = target, ["cache-control"] = "no-store" }, "");
                }
            case "transactions":
                {
                    var method = r.Method.ToUpperInvariant();
                    if (method is not "GET" and not "HEAD")
                    {
                        return JsonError(405, "method not allowed");
                    }
                    if (!manager.Config.StatusRoute)
                    {
                        return JsonError(404, "not found");
                    }
                    PaymentTransaction? payment;
                    try
                    {
                        payment = await payments.FindAsync(args[0], tctx);
                    }
                    catch (Exception failure)
                    {
                        manager.Log.Error("egypay status lookup failed", Attrs(("error", failure.Message)));
                        return JsonError(500, "status lookup failed");
                    }
                    return payment is null ? JsonError(404, "not found") : RespondJson(200, Json.Encode(payment.Frontend()));
                }
        }
        return JsonError(404, "not found");
    }

    /// <summary>
    /// Resolve the URL's tenant segment: none is the central application; a tenant needs tenancy
    /// and a known tenant (404 otherwise).
    /// </summary>
    public static async Task<((Ctx Ctx, PaymentService Payments)? Entered, HttpResponse? Error)> EnterAsync(EgypayManager manager, Ctx ctx, string tenant)
    {
        if (tenant.Length == 0)
        {
            return ((Owners.WithTenant(ctx, ""), manager.Payments().Scope(Scope.Central)), null);
        }
        if (manager.Tenancy is not { } tenants)
        {
            return (null, JsonError(404, "unknown tenant"));
        }
        TenantRecord? found;
        try
        {
            found = await tenants.TenantAsync(ctx, tenant);
        }
        catch (Exception error)
        {
            manager.Log.Error("egypay could not enter the tenant", Attrs(("tenant", tenant), ("error", error.Message)));
            return (null, JsonError(500, "tenant could not be entered"));
        }
        if (found is null)
        {
            return (null, JsonError(404, "unknown tenant"));
        }
        return ((Owners.WithTenant(ctx, tenant), manager.Payments().Scope(Scope.ForTenant(tenant))), null);
    }

    /// <summary>The provider-facing view of an HTTP request: method, lower-cased headers, the query in order and the raw body.</summary>
    public static IncomingRequest Incoming(HttpRequest r)
    {
        var body = r.Body.Length > MaxBody ? r.Body[..MaxBody] : r.Body;
        var request = new IncomingRequest(r.Method.ToUpperInvariant(), body);
        foreach (var (name, value) in r.Headers)
        {
            request.Headers[name.ToLowerInvariant()] = value;
        }
        request.Query = Form.Parse(SplitUrl(r.Url).Query);
        return request;
    }

    /// <summary>A return page with the payment's reference (when known) and status.</summary>
    public static string PageUrl(string baseUrl, string reference, string status)
    {
        var parts = new List<QueryPair>();
        if (reference.Length > 0)
        {
            parts.Add(new QueryPair("reference", reference));
        }
        parts.Add(new QueryPair("status", status));
        return baseUrl + (baseUrl.Contains('?', StringComparison.Ordinal) ? "&" : "?") + Form.Encode(parts);
    }

    /// <summary>
    /// Handle a customer coming back from provider's page: verify the return, inquire the
    /// payment (the query is never trusted to settle it) and pick the success, failure or pending page.
    /// </summary>
    public static async Task<string> ResolveReturnAsync(PaymentService p, string provider, IncomingRequest request, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var owner = p.Owner(ctx);
        var manager = p.Manager;
        var pages = manager.Config.Returns;
        var driver = await p.DriverForAsync(owner, provider, ctx);
        ReturnOutcome outcome;
        try
        {
            outcome = await driver.VerifyReturnAsync(ctx, request);
        }
        catch (Exception error)
        {
            manager.Log.Warn("egypay return failed verification", Attrs(("provider", provider), ("error", error.Message)));
            return PageUrl(pages.PendingUrl, "", "unverified");
        }
        var payment = await PaymentStore.FindForProviderAsync(p.In(ctx, owner), owner, provider, outcome.Reference, outcome.ProviderReference, null);
        if (payment is null)
        {
            return PageUrl(pages.PendingUrl, "", "unknown");
        }
        var status = payment.Status;
        try
        {
            if ((await p.SyncPaymentAsync(ctx, payment)).Payment is { } synced)
            {
                status = synced.Status;
            }
        }
        catch (Exception error)
        {
            manager.Log.Warn("egypay return inquiry failed", Attrs(("provider", provider), ("reference", payment.Reference), ("error", error.Message)));
        }
        var page = pages.PendingUrl;
        if (status.IsPaid() || status == PaymentStatus.Authorized)
        {
            page = pages.SuccessUrl;
        }
        else if (status.IsUnsuccessful())
        {
            page = pages.FailureUrl;
        }
        return PageUrl(page, payment.Reference, status.Wire());
    }
}
