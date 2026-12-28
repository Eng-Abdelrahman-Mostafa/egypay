using System.Globalization;
using System.Text;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Tenancy;

namespace Egypay.Commands;

/// <summary>Where a command writes.</summary>
public interface IConsole
{
    void Line(string text);

    void Info(string text);

    void Warn(string text);

    void Error(string text);

    void Table(IReadOnlyList<string> headers, IReadOnlyList<IReadOnlyList<string>> rows);
}

/// <summary>A console that collects what is written as lines of text.</summary>
public sealed class BufferConsole : IConsole
{
    private readonly object _lock = new();

    public List<string> Lines { get; } = [];

    private void Add(string text)
    {
        lock (_lock)
        {
            Lines.Add(text);
        }
    }

    public void Line(string text) => Add(text);

    public void Info(string text) => Add(text);

    public void Warn(string text) => Add(text);

    public void Error(string text) => Add(text);

    public void Table(IReadOnlyList<string> headers, IReadOnlyList<IReadOnlyList<string>> rows)
    {
        Add(string.Join(" | ", headers));
        foreach (var row in rows)
        {
            Add(string.Join(" | ", row));
        }
    }

    /// <summary>Everything written, one line each.</summary>
    public string Output()
    {
        var sb = new StringBuilder();
        foreach (var line in Lines)
        {
            sb.Append(line).Append('\n');
        }
        return sb.ToString();
    }
}

/// <summary>The kind of value a flag takes.</summary>
public enum FlagKind
{
    Bool,
    Uint,
    Int,
    List,
    String,
}

/// <summary>A flag definition: a value flag takes the next argument (or <c>--name=value</c>).</summary>
public sealed record FlagSpec(string Name, FlagKind Kind, object? Default = null);

/// <summary>Parsed flags.</summary>
public sealed class Flags
{
    private readonly Dictionary<string, object> _values = new(StringComparer.Ordinal);

    internal void Set(string name, object value) => _values[name] = value;

    public bool Bool(string name) => _values.TryGetValue(name, out var v) && v is true;

    public long Int(string name) => _values.TryGetValue(name, out var v) && v is long n ? n : 0;

    public string Text(string name) => _values.TryGetValue(name, out var v) && v is string s ? s : "";

    public List<string> List(string name) => _values.TryGetValue(name, out var v) && v is List<string> l ? l : [];

    /// <summary>Parse args against specs (Go flag syntax: -name or --name, value as next arg or after =).</summary>
    public static Flags Parse(IReadOnlyList<FlagSpec> specs, IReadOnlyList<string> args)
    {
        var flags = new Flags();
        foreach (var spec in specs)
        {
            flags.Set(spec.Name, spec.Kind switch
            {
                FlagKind.Bool => false,
                FlagKind.List => new List<string>(),
                FlagKind.String => spec.Default as string ?? "",
                _ => Convert.ToInt64(spec.Default ?? 0L, CultureInfo.InvariantCulture),
            });
        }
        for (var i = 0; i < args.Count; i++)
        {
            var arg = args[i];
            if (!arg.StartsWith('-') || arg is "-" or "--")
            {
                throw Errors.InvalidRequest($"unexpected argument `{arg}`");
            }
            var name = arg.StartsWith("--", StringComparison.Ordinal) ? arg[2..] : arg[1..];
            string? value = null;
            var eq = name.IndexOf('=', StringComparison.Ordinal);
            if (eq >= 0)
            {
                value = name[(eq + 1)..];
                name = name[..eq];
            }
            var spec = specs.FirstOrDefault(s => s.Name == name) ?? throw Errors.InvalidRequest($"flag provided but not defined: -{name}");
            if (spec.Kind == FlagKind.Bool)
            {
                flags.Set(name, value is null || value is "1" or "t" or "true" or "T" or "TRUE" or "True");
                continue;
            }
            if (value is null)
            {
                if (i + 1 >= args.Count)
                {
                    throw Errors.InvalidRequest($"flag needs an argument: -{name}");
                }
                value = args[++i];
            }
            switch (spec.Kind)
            {
                case FlagKind.List:
                    flags.List(name).Add(value);
                    break;
                case FlagKind.String:
                    flags.Set(name, value);
                    break;
                default:
                    var digits = spec.Kind == FlagKind.Uint ? value : value.StartsWith('-') ? value[1..] : value;
                    if (digits.Length == 0 || !digits.All(char.IsAsciiDigit) ||
                        !long.TryParse(value, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n))
                    {
                        throw Errors.InvalidRequest($"invalid value \"{value}\" for flag -{name}");
                    }
                    flags.Set(name, n);
                    break;
            }
        }
        return flags;
    }
}

/// <summary>A console command.</summary>
public interface ICommand
{
    string Name { get; }

    string Description { get; }

    /// <summary>The flags the command takes.</summary>
    IReadOnlyList<FlagSpec> Flags { get; }

    /// <summary>Run it; the exit code (0: success).</summary>
    Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output);
}

/// <summary>The outcome of a command run.</summary>
public sealed record CommandResult(string Output, int ExitCode);

/// <summary>
/// egypay's console commands: egypay:drivers, egypay:reconcile, egypay:webhooks:retry,
/// egypay:outbox (and the commands later slices register). The scoped ones take --tenant ID
/// (repeatable), --central and --all-tenants.
/// </summary>
public static class EgypayCommands
{
    private static readonly List<Func<EgypayManager, ICommand>> Extra = [];
    private static readonly object ExtraLock = new();

    /// <summary>The --tenant (repeatable), --all-tenants and --central flags of a scoped command.</summary>
    public static readonly IReadOnlyList<FlagSpec> ScopeFlags =
    [
        new("tenant", FlagKind.List),
        new("all-tenants", FlagKind.Bool),
        new("central", FlagKind.Bool),
    ];

    /// <summary>Add a command to every manager's list (the routing commands).</summary>
    public static void Register(Func<EgypayManager, ICommand> make)
    {
        lock (ExtraLock)
        {
            Extra.Add(make);
        }
    }

    /// <summary>egypay's console commands for manager.</summary>
    public static List<ICommand> All(EgypayManager manager)
    {
        List<ICommand> list = [new DriversCommand(manager), new ReconcileCommand(manager), new RetryWebhooksCommand(manager), new DeliverOutboxCommand(manager)];
        lock (ExtraLock)
        {
            list.AddRange(Extra.Select(m => m(manager)));
        }
        return list;
    }

    /// <summary>The owner keys a scoped command runs for ('' is the central application).</summary>
    public static async Task<List<string>> ScopeKeysAsync(EgypayManager manager, Ctx ctx, Flags flags)
    {
        if (flags.Bool("all-tenants"))
        {
            var tenants = manager.Tenancy ?? throw Errors.Config("--all-tenants needs tenancy");
            List<string> keys;
            try
            {
                keys = [.. await tenants.TenantsAsync(ctx)];
            }
            catch (Exception error) when (error is not EgypayException)
            {
                throw Errors.Framework(error.Message, error);
            }
            keys.Sort(StringComparer.Ordinal);
            keys.Add("");
            return keys;
        }
        var named = flags.List("tenant");
        if (named.Count == 0)
        {
            return [""];
        }
        var result = new List<string>(named);
        if (flags.Bool("central"))
        {
            result.Add("");
        }
        return result;
    }

    /// <summary>"central" or "tenant &lt;key&gt;".</summary>
    public static string ScopeLabel(string key) => key.Length == 0 ? "central" : "tenant " + key;

    /// <summary>The context and payment service of one owner.</summary>
    public static (Ctx Ctx, PaymentService Payments) InOwner(EgypayManager manager, Ctx ctx, string key) =>
        (Owners.WithTenant(ctx, key), manager.Payments().Scope(Owners.ScopeOf(key)));

    /// <summary>Minutes, at most 100 years.</summary>
    public static TimeSpan ClampMinutes(long minutes) => TimeSpan.FromMinutes(Math.Min(minutes, 52_560_000));

    /// <summary>
    /// Run the command a line names ("egypay:reconcile --older-than 1") among manager's commands
    /// with ctx; an error a command throws propagates.
    /// </summary>
    public static async Task<CommandResult> RunAsync(EgypayManager manager, string line, Ctx? ctx = null)
    {
        var fields = line.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        if (fields.Length == 0)
        {
            throw Errors.InvalidRequest("no command");
        }
        var command = All(manager).FirstOrDefault(c => c.Name == fields[0]) ?? throw Errors.InvalidRequest($"no command `{fields[0]}`");
        var flags = Flags.Parse(command.Flags, fields[1..]);
        var output = new BufferConsole();
        var exitCode = await command.RunAsync(manager.Bind(ctx), flags, output);
        return new CommandResult(output.Output(), exitCode);
    }
}

/// <summary>egypay:drivers lists the payment gateways, their configuration and capabilities.</summary>
internal sealed class DriversCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:drivers";

    public string Description => "List the payment gateways, their configuration and capabilities";

    public IReadOnlyList<FlagSpec> Flags => [];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var names = manager.Config.DriverNames();
        foreach (var name in manager.Names())
        {
            if (!names.Contains(name))
            {
                names.Add(name);
            }
        }
        names.Sort(StringComparer.Ordinal);
        var owner = Owners.CurrentOwner(ctx);
        var rows = new List<IReadOnlyList<string>>();
        foreach (var name in names)
        {
            Driver driver;
            Capabilities caps;
            IReadOnlyList<string> missing;
            try
            {
                driver = await manager.DriverForAsync(owner, name, ctx);
                caps = driver.Capabilities;
                missing = driver.Gateway.ConfigKeys.Missing(driver.Config);
            }
            catch (Exception)
            {
                continue;
            }
            var configured = missing.Count > 0 ? "no (missing " + string.Join(", ", missing) + ")" : "yes";
            if (!driver.Config.IsEnabled)
            {
                configured += ", disabled";
            }
            var proof = caps.SignatureCoversOutcome ? "signature" : "inquiry";
            rows.Add([name, driver.Config.Driver, driver.Config.Mode.Wire(), configured, string.Join(", ", caps.Operations), string.Join(", ", caps.Methods), proof]);
        }
        output.Table(["Name", "Driver", "Mode", "Configured", "Operations", "Methods", "Webhook proof"], rows);
        output.Info("default driver: " + manager.Config.Default);
        return 0;
    }
}

/// <summary>egypay:reconcile inquires open payments the provider never confirmed.</summary>
internal sealed class ReconcileCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:reconcile";

    public string Description => "Inquire open payments the provider never confirmed";

    public IReadOnlyList<FlagSpec> Flags => [new("older-than", FlagKind.Uint, 0L), new("limit", FlagKind.Int, 500L), .. EgypayCommands.ScopeFlags];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var keys = await EgypayCommands.ScopeKeysAsync(manager, ctx, flags);
        var minutes = flags.Int("older-than");
        if (minutes == 0)
        {
            minutes = manager.Config.ReconcileAfter;
        }
        var failures = 0;
        foreach (var key in keys)
        {
            var (octx, payments) = EgypayCommands.InOwner(manager, ctx, key);
            ReconcileReport report;
            try
            {
                report = await payments.ReconcileAsync(EgypayCommands.ClampMinutes(minutes), (int)flags.Int("limit"), octx);
            }
            catch (Exception error)
            {
                output.Error($"{EgypayCommands.ScopeLabel(key)}: {error.Message}");
                failures++;
                continue;
            }
            output.Line($"{EgypayCommands.ScopeLabel(key)}: {report.Checked} checked, {report.Changed} changed, {report.Failed.Count} failed");
            foreach (var f in report.Failed)
            {
                output.Warn(f.Reference + ": " + f.Error);
            }
            failures += report.Failed.Count;
        }
        return failures > 0 ? 1 : 0;
    }
}

/// <summary>egypay:webhooks:retry processes again the stored webhooks whose processing failed.</summary>
internal sealed class RetryWebhooksCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:webhooks:retry";

    public string Description => "Process again the stored webhooks whose processing failed";

    public IReadOnlyList<FlagSpec> Flags =>
        [new("older-than", FlagKind.Uint, 1L), new("limit", FlagKind.Int, 500L), new("max-attempts", FlagKind.Int, 20L), .. EgypayCommands.ScopeFlags];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var keys = await EgypayCommands.ScopeKeysAsync(manager, ctx, flags);
        var failures = 0;
        foreach (var key in keys)
        {
            var (octx, payments) = EgypayCommands.InOwner(manager, ctx, key);
            RetryReport result;
            try
            {
                result = await payments.RetryWebhooksAsync(EgypayCommands.ClampMinutes(flags.Int("older-than")), (int)flags.Int("limit"), flags.Int("max-attempts"), octx);
            }
            catch (Exception error)
            {
                output.Error($"{EgypayCommands.ScopeLabel(key)}: {error.Message}");
                failures++;
                continue;
            }
            output.Line($"{EgypayCommands.ScopeLabel(key)}: {result.Tried} retried, {result.Succeeded} processed");
            failures += result.Tried - result.Succeeded;
        }
        return failures > 0 ? 1 : 0;
    }
}

/// <summary>egypay:outbox delivers the payment events whose delivery failed.</summary>
internal sealed class DeliverOutboxCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:outbox";

    public string Description => "Deliver the payment events whose delivery failed";

    public IReadOnlyList<FlagSpec> Flags => [new("older-than", FlagKind.Uint, 1L), new("limit", FlagKind.Int, 500L), .. EgypayCommands.ScopeFlags];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var keys = await EgypayCommands.ScopeKeysAsync(manager, ctx, flags);
        var failures = 0;
        foreach (var key in keys)
        {
            var (octx, payments) = EgypayCommands.InOwner(manager, ctx, key);
            RetryReport result;
            try
            {
                result = await payments.DeliverOutboxAsync(EgypayCommands.ClampMinutes(flags.Int("older-than")), (int)flags.Int("limit"), octx);
            }
            catch (Exception error)
            {
                output.Error($"{EgypayCommands.ScopeLabel(key)}: {error.Message}");
                failures++;
                continue;
            }
            output.Line($"{EgypayCommands.ScopeLabel(key)}: {result.Tried} pending, {result.Succeeded} delivered");
            failures += result.Tried - result.Succeeded;
        }
        return failures > 0 ? 1 : 0;
    }
}
