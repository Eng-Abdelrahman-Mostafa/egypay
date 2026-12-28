using System.Globalization;
using MySqlConnector;
using Npgsql;

namespace Egypay.Db;

/// <summary>Database URLs (<c>mysql://</c>, <c>postgres://</c>, <c>sqlite:</c>) as ADO.NET connection strings.</summary>
public static class DatabaseUrl
{
    /// <summary>The engine and connection string (for SQLite, the file path) of a URL.</summary>
    public static (Engine Engine, string ConnectionString) Parse(string url)
    {
        if (url.StartsWith("sqlite:", StringComparison.Ordinal))
        {
            var path = url["sqlite:".Length..];
            if (path.StartsWith("//", StringComparison.Ordinal))
            {
                path = path[2..];
            }
            return (Engine.Sqlite, path);
        }
        if (!url.Contains("://", StringComparison.Ordinal))
        {
            return (Engine.Sqlite, url);
        }
        var uri = new Uri(url);
        var user = Uri.UnescapeDataString(uri.UserInfo.Split(':', 2)[0]);
        var password = uri.UserInfo.Contains(':', StringComparison.Ordinal) ? Uri.UnescapeDataString(uri.UserInfo.Split(':', 2)[1]) : "";
        var database = Uri.UnescapeDataString(uri.AbsolutePath.TrimStart('/'));
        switch (uri.Scheme)
        {
            case "mysql":
            case "mariadb":
                {
                    var b = new MySqlConnectionStringBuilder
                    {
                        Server = uri.Host,
                        Port = (uint)(uri.Port > 0 ? uri.Port : 3306),
                        UserID = user,
                        Password = password,
                    };
                    if (database.Length > 0)
                    {
                        b.Database = database;
                    }
                    return (Engine.MySql, b.ConnectionString);
                }
            case "postgres":
            case "postgresql":
            case "pgsql":
                {
                    var b = new NpgsqlConnectionStringBuilder
                    {
                        Host = uri.Host,
                        Port = uri.Port > 0 ? uri.Port : 5432,
                        Username = user,
                    };
                    if (password.Length > 0)
                    {
                        b.Password = password;
                    }
                    if (database.Length > 0)
                    {
                        b.Database = database;
                    }
                    return (Engine.Postgres, b.ConnectionString);
                }
        }
        throw new FormatException(string.Create(CultureInfo.InvariantCulture, $"egypay supports sqlite:, mysql:// and postgres:// URLs, not `{uri.Scheme}:`"));
    }

    /// <summary>A server URL with its database part replaced by name.</summary>
    public static string WithDatabase(string url, string name)
    {
        var q = url.IndexOf('?', StringComparison.Ordinal);
        var @base = q < 0 ? url : url[..q];
        var query = q < 0 ? "" : url[(q + 1)..];
        var i = @base.LastIndexOf('/');
        if (i < "postgres://".Length)
        {
            @base += "/";
            i = @base.Length - 1;
        }
        return @base[..(i + 1)] + name + (query.Length == 0 ? "" : "?" + query);
    }
}
