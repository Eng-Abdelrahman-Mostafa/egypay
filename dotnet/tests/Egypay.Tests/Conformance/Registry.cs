using System.Collections.Concurrent;
using System.Reflection;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Tests.Conformance;

/// <summary>Runs one vector case and returns what it produced.</summary>
public delegate Task<JsonNode?> VectorHandler(Ctx ctx, VectorCase c);

/// <summary>One <c>input.function</c> of a <c>signature.*</c> or <c>status_map.*</c> operation.</summary>
public delegate JsonNode? VectorFunction(JsonObject input);

/// <summary>
/// A set of operation handlers. Every non-abstract class implementing it in this assembly is found
/// by reflection, so each area adds its own file.
/// </summary>
public interface IHandlerSet
{
    void Register(HandlerRegistry registry);
}

/// <summary>The operation registry the vector runner dispatches on.</summary>
public sealed class HandlerRegistry
{
    private static readonly Lazy<HandlerRegistry> Shared = new(Build);
    private readonly ConcurrentDictionary<string, VectorHandler> _handlers = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, ConcurrentDictionary<string, VectorFunction>> _funcs = new(StringComparer.Ordinal);

    public static HandlerRegistry Instance => Shared.Value;

    public IReadOnlyCollection<string> Operations => _handlers.Keys.ToList();

    public bool Has(string operation) => _handlers.ContainsKey(operation);

    public VectorHandler? Get(string operation) => _handlers.TryGetValue(operation, out var h) ? h : null;

    /// <summary>Register an operation.</summary>
    public void Add(string operation, VectorHandler handler) => _handlers[operation] = handler;

    /// <summary>Register a synchronous operation.</summary>
    public void Add(string operation, Func<VectorCase, JsonNode?> handler) =>
        _handlers[operation] = (_, c) => Task.FromResult(handler(c));

    /// <summary>
    /// Register <c>input.function</c> dispatch tables (<c>signature.&lt;driver&gt;</c>,
    /// <c>status_map.&lt;driver&gt;</c>). An egypay error thrown by a function becomes <c>{"error": code}</c>.
    /// </summary>
    public void Funcs(string operation, IReadOnlyDictionary<string, VectorFunction> table)
    {
        var m = _funcs.GetOrAdd(operation, op =>
        {
            var dict = new ConcurrentDictionary<string, VectorFunction>(StringComparer.Ordinal);
            _handlers[op] = (_, c) =>
            {
                var name = Vectors.Str(c.Input, "function");
                if (!dict.TryGetValue(name, out var f))
                {
                    throw new InvalidOperationException($"{op}: no function `{name}`");
                }
                try
                {
                    return Task.FromResult(f(c.Input));
                }
                catch (EgypayException e)
                {
                    return Task.FromResult<JsonNode?>(new JsonObject { ["error"] = e.CodeString });
                }
            };
            return dict;
        });
        foreach (var (k, v) in table)
        {
            m[k] = v;
        }
    }

    private static HandlerRegistry Build()
    {
        var registry = new HandlerRegistry();
        var sets = typeof(HandlerRegistry).Assembly.GetTypes()
            .Where(t => typeof(IHandlerSet).IsAssignableFrom(t) && t is { IsAbstract: false, IsInterface: false })
            .OrderBy(t => t.FullName, StringComparer.Ordinal);
        foreach (var type in sets)
        {
            ((IHandlerSet)Activator.CreateInstance(type)!).Register(registry);
        }
        return registry;
    }
}
