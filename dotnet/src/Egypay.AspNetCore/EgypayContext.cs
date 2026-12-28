using Egypay.Gateway;
using Egypay.Payments;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.Options;

namespace Egypay.AspNetCore;

/// <summary>
/// egypay for the current request (a scoped service): the manager, the context bound to the
/// request's tenant (from <see cref="EgypayOptions.TenantOf"/>) and cancellation, and the payment
/// service on that tenant's records.
/// </summary>
public sealed class EgypayContext(EgypayManager manager, IHttpContextAccessor accessor, IOptions<EgypayOptions> options)
{
    private Ctx? _ctx;

    /// <summary>The manager.</summary>
    public EgypayManager Manager { get; } = manager;

    /// <summary>The request's context (tenant, cancellation, the manager's database).</summary>
    public async ValueTask<Ctx> CtxAsync()
    {
        if (_ctx is not null)
        {
            return _ctx;
        }
        var ctx = Manager.Bind();
        if (accessor.HttpContext is { } http)
        {
            ctx = ctx.WithCancellation(http.RequestAborted);
            if (options.Value.TenantOf is { } tenantOf && await tenantOf(http) is { Length: > 0 } tenant)
            {
                ctx = ctx.WithTenant(tenant);
            }
        }
        return _ctx = ctx;
    }

    /// <summary>The payment service on the request's owner's records.</summary>
    public PaymentService Payments() => Manager.Payments();
}
