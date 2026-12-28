namespace Egypay.Tests.Conformance;

/// <summary>
/// The database engines of this run: SQLite always; MySQL and PostgreSQL when
/// <c>EGYPAY_TEST_MYSQL_URL</c> / <c>EGYPAY_TEST_POSTGRES_URL</c> name a server.
/// </summary>
public static class Engines
{
    public static IReadOnlyList<string> Configured()
    {
        var engines = new List<string> { "sqlite" };
        if (Environment.GetEnvironmentVariable("EGYPAY_TEST_MYSQL_URL") is { Length: > 0 })
        {
            engines.Add("mysql");
        }
        if (Environment.GetEnvironmentVariable("EGYPAY_TEST_POSTGRES_URL") is { Length: > 0 })
        {
            engines.Add("postgres");
        }
        return engines;
    }
}
