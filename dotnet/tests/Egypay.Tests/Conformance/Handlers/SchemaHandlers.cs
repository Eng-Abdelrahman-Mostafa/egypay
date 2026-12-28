using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Gateway;
using Egypay.Migrations;
using Egypay.Testing;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>db.schema: migrate a fresh database and read its catalogue. Engines not configured are skipped.</summary>
public sealed class SchemaHandlers : IHandlerSet
{
    public void Register(HandlerRegistry r) => r.Add("db.schema", async (_, c) =>
    {
        var engine = TestDatabases.Parse(Str(c.Input, "engine"));
        if (TestDatabases.Server(engine) is null)
        {
            throw new NotPortedException($"{TestDatabases.Name(engine)} is not configured in this run");
        }
        return await SnapshotAsync(engine);
    });

    /// <summary>Migrates a fresh database of engine (the settings table, then the central set) and reads it.</summary>
    public static async Task<JsonObject> SnapshotAsync(Engine engine)
    {
        await using var fresh = await TestDatabases.FreshAsync(engine);
        foreach (var list in new[] { EgypayMigrations.SettingsTable(), EgypayMigrations.Central() })
        {
            await Migrator.MigrateAsync(fresh.Db, list);
        }
        return await ReadSchemaAsync(fresh.Db, fresh.Name);
    }

    private static async Task<List<string?[]>> RowsAsync(Database db, string sql)
    {
        var output = new List<string?[]>();
        foreach (var row in await db.QueryAsync(sql))
        {
            var cells = new List<string?>();
            for (var i = 0; row.Has("c" + i); i++)
            {
                cells.Add(row.TextOrNull("c" + i));
            }
            output.Add([.. cells]);
        }
        return output;
    }

    private static string Val(string? s) => s ?? "";

    private static JsonArray Split(string s) => Json.StringArray(s.Split(','));

    /// <summary>Every table but <c>migrations</c>, by name, as {columns, indexes}.</summary>
    public static async Task<JsonObject> ReadSchemaAsync(Database db, string database)
    {
        var q = db.Engine switch
        {
            Engine.Sqlite => "SELECT name AS c0 FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            Engine.Postgres => "SELECT CAST(table_name AS TEXT) AS c0 FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name",
            _ => $"SELECT CAST(TABLE_NAME AS CHAR) AS c0 FROM information_schema.TABLES WHERE TABLE_SCHEMA = '{database}' ORDER BY TABLE_NAME",
        };
        var output = new JsonObject();
        foreach (var t in await RowsAsync(db, q))
        {
            var table = Val(t[0]);
            if (table == "migrations")
            {
                continue;
            }
            var columns = new JsonArray();
            var indexes = new JsonArray();
            switch (db.Engine)
            {
                case Engine.Sqlite:
                    foreach (var r in await RowsAsync(db, $"SELECT name AS c0, type AS c1, CAST(\"notnull\" AS TEXT) AS c2, dflt_value AS c3, CAST(pk AS TEXT) AS c4 FROM pragma_table_info('{table}') ORDER BY cid"))
                    {
                        columns.Add(new JsonObject
                        {
                            ["name"] = r[0],
                            ["type"] = Val(r[1]).ToLowerInvariant(),
                            ["nullable"] = r[2] == "0" && r[4] == "0",
                            ["default"] = r[3],
                            ["primary"] = r[4] != "0",
                        });
                    }
                    foreach (var r in await RowsAsync(db, $"SELECT name AS c0, CAST(\"unique\" AS TEXT) AS c1, origin AS c2 FROM pragma_index_list('{table}') ORDER BY name"))
                    {
                        var cols = await RowsAsync(db, $"SELECT name AS c0 FROM pragma_index_info('{Val(r[0])}') ORDER BY seqno");
                        var names = cols.Where(x => x[0] is not null).Select(x => x[0]!);
                        var name = r[2] == "c" ? Val(r[0]) : $"({Val(r[2])})";
                        indexes.Add(new JsonObject { ["name"] = name, ["columns"] = Json.StringArray(names), ["unique"] = r[1] == "1" });
                    }
                    break;
                case Engine.Postgres:
                    foreach (var r in await RowsAsync(db, $"SELECT CAST(column_name AS TEXT) AS c0, CAST(data_type AS TEXT) AS c1, CAST(character_maximum_length AS TEXT) AS c2, CAST(numeric_precision AS TEXT) AS c3, CAST(numeric_scale AS TEXT) AS c4, CAST(is_nullable AS TEXT) AS c5, CAST(column_default AS TEXT) AS c6 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '{table}' ORDER BY ordinal_position"))
                    {
                        var kind = Val(r[1]);
                        if (r[2] is not null)
                        {
                            kind = $"{kind}({r[2]})";
                        }
                        else if (kind == "numeric" && r[3] is not null && r[4] is not null)
                        {
                            kind = $"numeric({r[3]},{r[4]})";
                        }
                        columns.Add(new JsonObject { ["name"] = r[0], ["type"] = kind, ["nullable"] = r[5] == "YES", ["default"] = r[6] });
                    }
                    foreach (var r in await RowsAsync(db, $"SELECT CAST(i.relname AS TEXT) AS c0, CAST(ix.indisunique AS TEXT) AS c1, CAST(ix.indisprimary AS TEXT) AS c2, array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') AS c3 FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '{table}' ORDER BY i.relname"))
                    {
                        indexes.Add(new JsonObject { ["name"] = r[2] == "true" ? "(primary)" : r[0], ["columns"] = Split(Val(r[3])), ["unique"] = r[1] == "true" });
                    }
                    break;
                default:
                    foreach (var r in await RowsAsync(db, $"SELECT CAST(COLUMN_NAME AS CHAR) AS c0, CAST(COLUMN_TYPE AS CHAR) AS c1, CAST(IS_NULLABLE AS CHAR) AS c2, CAST(COLUMN_DEFAULT AS CHAR) AS c3, CAST(EXTRA AS CHAR) AS c4 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' ORDER BY ORDINAL_POSITION"))
                    {
                        columns.Add(new JsonObject { ["name"] = r[0], ["type"] = r[1], ["nullable"] = r[2] == "YES", ["default"] = r[3], ["extra"] = Val(r[4]) });
                    }
                    foreach (var r in await RowsAsync(db, $"SELECT CAST(INDEX_NAME AS CHAR) AS c0, CAST(NON_UNIQUE AS CHAR) AS c1, CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) AS c2 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME"))
                    {
                        indexes.Add(new JsonObject { ["name"] = r[0] == "PRIMARY" ? "(primary)" : r[0], ["columns"] = Split(Val(r[2])), ["unique"] = r[1] == "0" });
                    }
                    break;
            }
            output[table] = new JsonObject { ["columns"] = columns, ["indexes"] = indexes };
        }
        return output;
    }
}
