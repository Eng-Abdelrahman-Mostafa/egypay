using Egypay.Commands;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Http;
using Egypay.Migrations;
using Egypay.Payments;
using Egypay.Store;

namespace Egypay.Testing;

/// <summary>A test clock: it stands still until moved.</summary>
public sealed class TestClock(DateTimeOffset start) : TimeProvider
{
    private readonly object _lock = new();
    private DateTimeOffset _now = start;

    /// <summary>The clock's time.</summary>
    public DateTimeOffset Now
    {
        get
        {
            lock (_lock)
            {
                return _now;
            }
        }
    }

    public override DateTimeOffset GetUtcNow() => Now;

    /// <summary>Move the clock on by span.</summary>
    public void Advance(TimeSpan span)
    {
        lock (_lock)
        {
            _now += span;
        }
    }

    /// <summary>Move the clock to at.</summary>
    public void Set(DateTimeOffset at)
    {
        lock (_lock)
        {
            _now = at;
        }
    }

    /// <summary>ctx reading time from the clock.</summary>
    public Ctx Context(Ctx? ctx = null) => (ctx ?? Ctx.Background).WithClock(this);
}

/// <summary>
/// Records the events egypay dispatches. It is an <see cref="IEventDispatcher"/>;
/// <see cref="FailOn{T}"/> makes it fail events of a type, to test redelivery. Safe for
/// concurrent use.
/// </summary>
public sealed class Recorder : IEventDispatcher
{
    private readonly object _lock = new();
    private readonly List<EgypayEvent> _events = [];
    private readonly Dictionary<string, Exception> _fail = new(StringComparer.Ordinal);

    public Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx)
    {
        lock (_lock)
        {
            if (_fail.TryGetValue(egypayEvent.Name, out var error))
            {
                throw error;
            }
            _events.Add(egypayEvent);
        }
        return Task.CompletedTask;
    }

    /// <summary>Make events of type T fail with error (null stops failing them).</summary>
    public void FailOn<T>(Exception? error)
        where T : EgypayEvent
    {
        lock (_lock)
        {
            if (error is null)
            {
                _fail.Remove(typeof(T).Name);
            }
            else
            {
                _fail[typeof(T).Name] = error;
            }
        }
    }

    /// <summary>Every recorded event, in order.</summary>
    public List<EgypayEvent> All()
    {
        lock (_lock)
        {
            return [.. _events];
        }
    }

    /// <summary>Forget the recorded events.</summary>
    public void Reset()
    {
        lock (_lock)
        {
            _events.Clear();
        }
    }

    /// <summary>The recorded events of type T.</summary>
    public List<T> Of<T>()
        where T : EgypayEvent
    {
        lock (_lock)
        {
            return [.. _events.OfType<T>()];
        }
    }

    /// <summary>How many events of type T were recorded.</summary>
    public int Count<T>()
        where T : EgypayEvent => Of<T>().Count;
}

/// <summary>
/// Test helpers for code that takes payments with egypay: a manager on a migrated database with
/// the fake driver as the default gateway, an event recorder, a controllable clock and helpers to
/// post webhooks and returns through the HTTP routes.
/// </summary>
public static class EgypayTest
{
    /// <summary>When every harness's clock starts.</summary>
    public static readonly DateTimeOffset Start = new(2026, 1, 15, 10, 0, 0, TimeSpan.Zero);

    /// <summary>
    /// The test environment: the application at https://shop.test, the fake driver as the
    /// default gateway with its test secret, the status route on and the return pages /paid,
    /// /failed and /pending.
    /// </summary>
    public static Dictionary<string, string> Env() => new(StringComparer.Ordinal)
    {
        ["APP_URL"] = "https://shop.test",
        ["EGYPAY_DEFAULT"] = "fake",
        ["EGYPAY_FAKE_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_STATUS_ROUTE"] = "true",
        ["EGYPAY_RETURN_SUCCESS_URL"] = "/paid",
        ["EGYPAY_RETURN_FAILURE_URL"] = "/failed",
        ["EGYPAY_RETURN_PENDING_URL"] = "/pending",
    };

    /// <summary>The test configuration (<see cref="Env"/>) with extra variables on top.</summary>
    public static EgypayConfig Config(params IReadOnlyDictionary<string, string>[] extra)
    {
        var vars = Env();
        foreach (var map in extra)
        {
            foreach (var (k, v) in map)
            {
                vars[k] = v;
            }
        }
        return EgypayConfig.FromEnv(EgypayConfig.MapEnv(vars));
    }

    /// <summary>A config function for <see cref="EnginesAsync"/> with extra variables.</summary>
    public static Func<EgypayConfig> ConfigWith(IReadOnlyDictionary<string, string> extra) => () => Config(extra);

    /// <summary>Run egypay's migrations on db.</summary>
    public static Task MigrateAsync(Database db) => Migrator.MigrateAsync(db, EgypayMigrations.AllMigrations());

    /// <summary>A harness on db (migrated here) with config (<see cref="Config"/> when null).</summary>
    public static async Task<Harness> NewHarnessAsync(Database db, EgypayConfig? config = null)
    {
        await MigrateAsync(db);
        var clock = new TestClock(Start);
        var events = new Recorder();
        var manager = new EgypayManager(config ?? Config()).SetDatabase(db).SetEvents(events).SetLogger(NoopLogger.Instance);
        return new Harness(db, manager, events, clock, clock.Context());
    }

    /// <summary>A harness on a fresh database of engine (null when the engine is not configured); dispose it when done.</summary>
    public static async Task<Harness?> FreshAsync(Engine engine, Func<EgypayConfig>? config = null)
    {
        if (TestDatabases.Server(engine) is null)
        {
            return null;
        }
        var database = await TestDatabases.FreshAsync(engine);
        Harness h;
        try
        {
            h = await NewHarnessAsync(database.Db, config?.Invoke());
        }
        catch
        {
            await database.DisposeAsync();
            throw;
        }
        h.Engine = engine;
        h.OnClose(() => database.DisposeAsync().AsTask());
        return h;
    }

    /// <summary>
    /// Run fn once per configured engine (SQLite always; MySQL and PostgreSQL when
    /// EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL are set), each on a fresh migrated
    /// database. A failure names the engine.
    /// </summary>
    public static async Task EnginesAsync(Func<EgypayConfig>? config, Func<Harness, Task> fn)
    {
        foreach (var engine in TestDatabases.Configured())
        {
            await using var h = await FreshAsync(engine, config) ?? throw new InvalidOperationException("engine not configured");
            try
            {
                await fn(h);
            }
            catch (Exception error)
            {
                throw new EngineFailedException(engine, error);
            }
        }
    }

    /// <summary>The egypay error code of what task throws ('' when it completes; <c>foreign: …</c> for another error).</summary>
    public static async Task<string> CodeAsync(Func<Task> task)
    {
        try
        {
            await task();
            return "";
        }
        catch (Exception error)
        {
            return CodeOf(error);
        }
    }

    /// <summary>error's egypay error code ('' for null; <c>foreign: …</c> for another error).</summary>
    public static string CodeOf(Exception? error) => error switch
    {
        null => "",
        EgypayException e => e.CodeString,
        _ => "foreign: " + error.Message,
    };

    /// <summary>What task throws (throws when it completes).</summary>
    public static async Task<Exception> RejectionAsync(Func<Task> task)
    {
        try
        {
            await task();
        }
        catch (Exception error)
        {
            return error;
        }
        throw new InvalidOperationException("expected an error");
    }
}

/// <summary>A test failure on one engine.</summary>
public sealed class EngineFailedException(Engine engine, Exception inner)
    : Exception($"[{TestDatabases.Name(engine)}] {inner.Message}", inner)
{
    public Engine Engine { get; } = engine;
}

/// <summary>An egypay manager on a migrated database, with the fake driver as the default gateway, an event recorder and a test clock.</summary>
public sealed class Harness : IAsyncDisposable
{
    private readonly List<Func<Task>> _cleanup = [];

    public Harness(Database db, EgypayManager manager, Recorder events, TestClock clock, Ctx context)
    {
        Db = db;
        Manager = manager;
        Events = events;
        Clock = clock;
        Context = context;
        Fake = manager.Fake("fake");
    }

    /// <summary>The engine the harness runs on.</summary>
    public Engine Engine { get; set; }

    public Database Db { get; }

    public EgypayManager Manager { get; set; }

    public Recorder Events { get; }

    public TestClock Clock { get; }

    /// <summary>The context calls run with (the test clock).</summary>
    public Ctx Context { get; set; }

    /// <summary>The fake driver behind the <c>fake</c> gateway.</summary>
    public FakeGateway Fake { get; set; }

    /// <summary>The payment service.</summary>
    public PaymentService Payments() => Manager.Payments();

    /// <summary>Send request (its method, headers and body) to egypay's routes at path with the harness's context.</summary>
    public Task<HttpResponse> SendAsync(string method, string path, IncomingRequest? request = null)
    {
        var r = new HttpRequest(method, path, request?.Body);
        if (request is not null)
        {
            foreach (var (name, value) in request.Headers)
            {
                r.Headers[name] = value;
            }
        }
        return Manager.ServeAsync(r, Context);
    }

    /// <summary>Post a webhook to path.</summary>
    public Task<HttpResponse> PostAsync(string path, IncomingRequest request) => SendAsync("POST", path, request);

    /// <summary>Request path.</summary>
    public Task<HttpResponse> GetAsync(string path) => SendAsync("GET", path);

    /// <summary>Start a payment of minor EGP piastres on the default gateway.</summary>
    public Task<StartedPayment> CheckoutAsync(long minor) => Payments().CheckoutAsync("", new CheckoutRequest(new Money(minor, "EGP")), Context);

    /// <summary>The harness's context bound to its database.</summary>
    public Ctx DbContext() => Context.WithDatabase(Db);

    /// <summary>How many rows table holds.</summary>
    public Task<long> CountAsync(string table) => Db.Table(table).CountAsync();

    /// <summary>Every stored webhook receipt, oldest first.</summary>
    public async Task<List<WebhookReceipt>> ReceiptsAsync()
    {
        var ids = await Db.Table(PaymentStore.Receipts).OrderBy("id").PluckAsync("id");
        var list = new List<WebhookReceipt>();
        foreach (var id in ids)
        {
            if (await PaymentStore.FindReceiptIdAsync(DbContext(), Row.ToLong(id)) is { } receipt)
            {
                list.Add(receipt);
            }
        }
        return list;
    }

    /// <summary>Every outbox row, oldest first.</summary>
    public async Task<List<OutboxEntry>> OutboxRowsAsync()
    {
        var ids = await Db.Table(PaymentStore.Transactions).OrderBy("id").PluckAsync("id");
        var list = new List<OutboxEntry>();
        foreach (var id in ids)
        {
            list.AddRange(await PaymentStore.OutboxForAsync(DbContext(), Row.ToLong(id)));
        }
        return [.. list.OrderBy(e => e.Id)];
    }

    /// <summary>Run one of egypay's console commands with the harness's context (its clock and database).</summary>
    public Task<CommandResult> CommandAsync(string line) => EgypayCommands.RunAsync(Manager, line, DbContext());

    /// <summary>Run fn when the harness is disposed.</summary>
    public void OnClose(Func<Task> fn) => _cleanup.Add(fn);

    public async ValueTask DisposeAsync()
    {
        var cleanup = _cleanup.ToList();
        _cleanup.Clear();
        cleanup.Reverse();
        foreach (var fn in cleanup)
        {
            await fn();
        }
    }
}
