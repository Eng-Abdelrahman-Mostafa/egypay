using Egypay.Events;
using Egypay.Gateway;
using Microsoft.Extensions.DependencyInjection;

namespace Egypay.AspNetCore;

/// <summary>
/// Handles one kind of egypay event. Register implementations in DI (scoped or transient); each
/// event is handled in a DI scope of its own, after the database transaction that produced it
/// committed.
/// </summary>
public interface IEgypayEventHandler<in TEvent>
    where TEvent : EgypayEvent
{
    /// <summary>Handle the event.</summary>
    Task HandleAsync(TEvent egypayEvent, Ctx ctx);
}

/// <summary>Handles every egypay event (register in DI).</summary>
public interface IEgypayEventHandler : IEgypayEventHandler<EgypayEvent>;

/// <summary>Dispatches egypay's events to the <see cref="IEgypayEventHandler{TEvent}"/>s registered in DI.</summary>
public sealed class ServiceProviderEventDispatcher(IServiceScopeFactory scopes) : IEventDispatcher
{
    /// <inheritdoc/>
    public async Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx)
    {
        await using var scope = scopes.CreateAsyncScope();
        var type = typeof(IEgypayEventHandler<>).MakeGenericType(egypayEvent.GetType());
        foreach (var handler in scope.ServiceProvider.GetServices(type))
        {
            if (handler is not null)
            {
                await (Task)type.GetMethod(nameof(IEgypayEventHandler<EgypayEvent>.HandleAsync))!.Invoke(handler, [egypayEvent, ctx])!;
            }
        }
        foreach (var handler in scope.ServiceProvider.GetServices<IEgypayEventHandler<EgypayEvent>>())
        {
            await handler.HandleAsync(egypayEvent, ctx);
        }
        foreach (var handler in scope.ServiceProvider.GetServices<IEgypayEventHandler>())
        {
            await handler.HandleAsync(egypayEvent, ctx);
        }
    }
}
