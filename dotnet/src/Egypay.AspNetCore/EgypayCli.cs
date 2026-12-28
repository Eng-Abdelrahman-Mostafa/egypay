using System.Globalization;
using Egypay.Gateway;
using Egypay.Migrations;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

namespace Egypay.AspNetCore;

/// <summary>
/// egypay's console commands inside the application (with its configuration, database and DI):
/// call <see cref="RunAsync(IServiceProvider, IReadOnlyList{string}, TextWriter?, TextWriter?)"/>
/// from <c>Program.cs</c> when the first argument is an egypay command.
/// <code>
/// var app = builder.Build();
/// if (EgypayCli.IsCommand(args)) return await EgypayCli.RunAsync(app.Services, args);
/// </code>
/// </summary>
public static class EgypayCli
{
    /// <summary>The command that runs egypay's migrations on the configured database.</summary>
    public const string MigrateCommand = "egypay:migrate";

    /// <summary>Whether args name an egypay command (<c>egypay:…</c>).</summary>
    public static bool IsCommand(IReadOnlyList<string> args) =>
        args.Count > 0 && args[0].StartsWith("egypay:", StringComparison.Ordinal);

    /// <summary>Run the egypay command args name with the host's services; the exit code.</summary>
    public static Task<int> RunAsync(this IHost host, IReadOnlyList<string> args, TextWriter? output = null, TextWriter? error = null) =>
        RunAsync(host.Services, args, output, error);

    /// <summary>
    /// Run the egypay command args name (<c>["egypay:reconcile", "--older-than", "30"]</c>); the exit
    /// code. <c>egypay:migrate</c> runs the migrations; <c>egypay:list</c> (or no command) lists them.
    /// </summary>
    public static async Task<int> RunAsync(IServiceProvider services, IReadOnlyList<string> args, TextWriter? output = null, TextWriter? error = null)
    {
        output ??= Console.Out;
        error ??= Console.Error;
        var manager = services.GetRequiredService<EgypayManager>();
        var name = args.Count == 0 ? "egypay:list" : args[0];
        try
        {
            if (name is "egypay:list" or "list" or "--help" or "-h")
            {
                var rows = manager.Commands().Select(c => (Name: c.Name, Description: c.Description)).Append((Name: MigrateCommand, Description: "Run egypay's database migrations")).ToList();
                var width = rows.Max(r => r.Name.Length);
                foreach (var (n, description) in rows)
                {
                    await output.WriteLineAsync(n.PadRight(width) + "  " + description);
                }
                return 0;
            }
            if (name == MigrateCommand)
            {
                var db = manager.Database ?? throw Errors.Config("egypay:migrate needs a database (ConnectionStrings:Egypay)");
                var ran = await Migrator.MigrateAsync(db, EgypayMigrations.Central());
                await output.WriteLineAsync(string.Create(CultureInfo.InvariantCulture, $"{ran} migration{(ran == 1 ? "" : "s")} ran"));
                return 0;
            }
            var result = await manager.RunCommandAsync(string.Join(' ', args));
            await output.WriteAsync(result.Output);
            return result.ExitCode;
        }
        catch (Exception e) when (e is EgypayException or InvalidOperationException or ArgumentException)
        {
            await error.WriteLineAsync(e.Message);
            return 2;
        }
    }
}
