using Egypay.Gateway;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;

namespace Egypay.AspNetCore;

/// <summary>Maps egypay's routes onto an ASP.NET Core application.</summary>
public static class EgypayEndpoints
{
    /// <summary>
    /// Map egypay's minimal-API routes under <c>/{prefix}</c> (the configuration's
    /// <c>EGYPAY_PREFIX</c>, default <c>egypay</c>): webhooks, the shared callback, the return page and
    /// the status lookup, each reading the request's raw body (webhook signatures cover the exact
    /// bytes). The routing admin routes (<c>/{prefix}/routing/…</c>) are mapped too and require the
    /// <see cref="EgypayOptions.AdminPolicy"/> authorization policy; they answer 404 unless
    /// <c>EGYPAY_ROUTING_ADMIN_ROUTES</c> is on. Every route answers 404 while
    /// <c>EGYPAY_ROUTES</c> is off.
    /// </summary>
    public static RouteGroupBuilder MapEgypay(this IEndpointRouteBuilder endpoints)
    {
        var manager = endpoints.ServiceProvider.GetRequiredService<EgypayManager>();
        var options = endpoints.ServiceProvider.GetRequiredService<IOptions<EgypayOptions>>().Value;
        var prefix = "/" + manager.Config.Prefix.Trim('/');
        var group = endpoints.MapGroup(prefix);
        group.MapMethods("/webhooks/{driver}/{tenant?}", Any, Serve).WithName("egypay.webhook").DisableAntiforgery();
        group.MapMethods("/callback/{tenant?}", Any, Serve).WithName("egypay.callback").DisableAntiforgery();
        group.MapMethods("/return/{driver}/{tenant?}", Any, Serve).WithName("egypay.return").DisableAntiforgery();
        group.MapGet("/transactions/{reference}/{tenant?}", Serve).WithName("egypay.status");
        group.MapMethods("/routing/{**rest}", Any, ServeAdmin).WithName("egypay.routing").RequireAuthorization(options.AdminPolicy).DisableAntiforgery();
        return group;
    }

    private static readonly string[] Any = ["GET", "POST", "PUT", "PATCH", "DELETE"];

    /// <summary>The framework-free request egypay's routes take for an ASP.NET Core request (raw body).</summary>
    public static async Task<Http.HttpRequest> ToEgypayRequestAsync(HttpRequest request)
    {
        using var buffer = new MemoryStream();
        await request.Body.CopyToAsync(buffer, request.HttpContext.RequestAborted);
        // egypay's routes match the path under the application's base path.
        var r = new Http.HttpRequest(request.Method, request.Path + request.QueryString, buffer.ToArray());
        foreach (var (name, values) in request.Headers)
        {
            r.Headers[name] = values.ToString();
        }
        return r;
    }

    /// <summary>Write egypay's response.</summary>
    public static async Task WriteAsync(HttpResponse response, Http.HttpResponse result)
    {
        response.StatusCode = result.Status;
        foreach (var (name, value) in result.Headers)
        {
            if (name.Equals("content-length", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }
            response.Headers[name] = value;
        }
        if (result.Body.Length > 0)
        {
            await response.WriteAsync(result.Body, response.HttpContext.RequestAborted);
        }
    }

    private static async Task Serve(HttpContext http)
    {
        var egypay = http.RequestServices.GetRequiredService<EgypayContext>();
        var request = await ToEgypayRequestAsync(http.Request);
        var ctx = await egypay.CtxAsync();
        var result = await egypay.Manager.ServeAsync(request, ctx);
        await WriteAsync(http.Response, result);
    }

    private static async Task ServeAdmin(HttpContext http)
    {
        var egypay = http.RequestServices.GetRequiredService<EgypayContext>();
        var request = await ToEgypayRequestAsync(http.Request);
        var ctx = await egypay.CtxAsync();
        var actor = http.User.Identity?.Name is { Length: > 0 } name ? name : "admin";
        var result = await egypay.Manager.ServeAsync(request, RoutingAdminActor.With(ctx, actor));
        await WriteAsync(http.Response, result);
    }
}

/// <summary>The actor the authorization policy admitted to the routing admin routes, carried on the context.</summary>
public static class RoutingAdminActor
{
    private static readonly AsyncLocal<string?> Current = new();

    /// <summary>The context with the admitted actor (the routing admin's gate reads it with <see cref="Of"/>).</summary>
    public static Ctx With(Ctx ctx, string actor)
    {
        Current.Value = actor;
        return ctx;
    }

    /// <summary>The actor admitted for the current request, or null.</summary>
    public static string? Of(Ctx ctx) => Current.Value;
}
