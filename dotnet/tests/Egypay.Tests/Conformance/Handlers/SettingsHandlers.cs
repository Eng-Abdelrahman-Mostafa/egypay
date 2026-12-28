using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Settings;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>The settings operations: Laravel Crypt, PHP serialization and settings-backed credentials.</summary>
public sealed class SettingsHandlers : IHandlerSet
{
    /// <summary>A config with its secrets exposed (test values).</summary>
    private static JsonObject ConfigJson(DriverConfig config)
    {
        var credentials = new JsonObject();
        foreach (var (k, v) in config.Credentials)
        {
            credentials[k] = v.Expose();
        }
        var options = new JsonObject();
        foreach (var (k, v) in config.Options)
        {
            options[k] = v;
        }
        return new JsonObject
        {
            ["name"] = config.Name,
            ["driver"] = config.Driver,
            ["mode"] = config.Mode.Wire(),
            ["credentials"] = credentials,
            ["options"] = options,
        };
    }

    /// <summary>Run f; an egypay error becomes its vector form.</summary>
    private static JsonObject Attempt(Func<JsonObject> f)
    {
        try
        {
            return f();
        }
        catch (EgypayException e)
        {
            return ErrorJson(e);
        }
    }

    private static CredentialMap MapOf(JsonObject value)
    {
        var m = new CredentialMap(Str(value, "group"));
        foreach (var f in value["fields"] as JsonArray ?? [])
        {
            var field = f as JsonObject ?? [];
            var key = Str(field, "key");
            var property = Str(field, "property");
            _ = Str(field, "kind") switch
            {
                "option" => m.Field(key, property),
                "secret" => m.Secret(key, property),
                "encrypted" => m.Encrypted(key, property),
                "maybe_encrypted" => m.MaybeEncrypted(key, property),
                var kind => throw new InvalidOperationException("unknown field kind " + kind),
            };
        }
        if (OptStr(value, "mode") is { } mode)
        {
            m.ModeField(mode);
        }
        if (OptStr(value, "enabled") is { } enabled)
        {
            m.EnabledField(enabled);
        }
        if (OptStr(value, "driver") is { } driver)
        {
            m.Driver(driver);
        }
        return m;
    }

    private static async Task<JsonNode?> CredentialsAsync(Ctx ctx, VectorCase c)
    {
        var provider = new MemorySettingsProvider();
        foreach (var r in c.Input["rows"] as JsonArray ?? [])
        {
            var row = r as JsonObject ?? [];
            var value = Json.Decode(Str(row, "payload"));
            provider.Set(OptStr(row, "owner") ?? "", Str(row, "group"), Str(row, "name"), new SettingValue(value, Json.IsTrue(row["locked"])));
        }
        var name = Str(c.Input, "name");
        var reader = new Credentials(provider)
            .Map(name, MapOf(Obj(c.Input, "map")))
            .WithCrypt(Crypt.Create(Str(c.Input, "app_key")))
            .InheritCentral(Json.IsTrue(c.Input["inherit_central"]));
        var owner = OptStr(c.Input, "owner") ?? "";
        try
        {
            return new JsonObject { ["result"] = ConfigJson(await reader.ReadAsync(ctx, owner, name)) };
        }
        catch (EgypayException e)
        {
            return ErrorJson(e);
        }
    }

    public void Register(HandlerRegistry r)
    {
        r.Add("crypt.decrypt", c =>
        {
            var crypt = Crypt.Create(Str(c.Input, "app_key"));
            var payload = Str(c.Input, "payload");
            return Attempt(() => new JsonObject
            {
                ["value"] = Json.IsTrue(c.Input["serialized"]) ? crypt.Decrypt(payload) : crypt.DecryptString(payload),
            });
        });
        r.Add("php.serialize", c => Attempt(() => new JsonObject { ["serialized"] = Php.Serialize(c.Input["value"]) }));
        r.Add("php.unserialize", c => Attempt(() => new JsonObject { ["value"] = Php.Unserialize(Str(c.Input, "serialized")) }));
        r.Add("settings.looks_encrypted", c => new JsonObject { ["encrypted"] = Credentials.LooksEncrypted(Str(c.Input, "value")) });
        r.Add("settings.credentials", CredentialsAsync);
    }
}
