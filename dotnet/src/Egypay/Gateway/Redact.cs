using System.Text;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>Redaction of provider payloads and texts (R9, R41).</summary>
public static class Redact
{
    private static readonly HashSet<string> SensitiveKeys =
    [
        "authorization", "apikey", "secretkey", "secret", "hmac", "hmacsecret", "password",
        "apipassword", "token", "authtoken", "paymenttoken", "clientsecret", "securekey", "serverkey",
        "privatekey", "publickey", "cvv", "cvc", "cardnumber", "pan", "cardtoken", "carddatatoken",
        "vendorkey", "providerkey", "signature", "securehash", "messagesignature", "hashkey", "hash",
        "sha512", "xkashiersignature", "myfatoorahsignature",
    ];

    private static string Normalized(string key)
    {
        var sb = new StringBuilder(key.Length);
        foreach (var ch in key)
        {
            if (ch is '_' or '-')
            {
                continue;
            }
            sb.Append(char.ToLowerInvariant(ch));
        }
        return sb.ToString();
    }

    /// <summary>Whether a key's value is always redacted (compared lower case without <c>_</c> and <c>-</c>).</summary>
    public static bool IsSensitiveKey(string key) => SensitiveKeys.Contains(Normalized(key));

    /// <summary>A copy of a JSON value with sensitive keys' values and every secret inside strings redacted.</summary>
    public static JsonNode? Value(JsonNode? value, IReadOnlyList<string> secrets)
    {
        switch (value)
        {
            case null:
                return null;
            case JsonArray array:
                return Json.Array(array.Select(item => Value(item, secrets)));
            case JsonObject obj:
                {
                    var output = new JsonObject();
                    foreach (var (key, entry) in obj)
                    {
                        output[key] = IsSensitiveKey(key) && entry is not null && Json.Kind(entry) != System.Text.Json.JsonValueKind.Null
                            ? JsonValue.Create(Secret.Redacted)
                            : Value(entry, secrets);
                    }
                    return output;
                }
            default:
                if (Json.AsString(value) is { } s)
                {
                    return JsonValue.Create(Text(s, secrets));
                }
                return value.DeepClone();
        }
    }

    /// <summary>A text with every secret (four bytes or more) replaced.</summary>
    public static string Text(string text, IReadOnlyList<string> secrets)
    {
        foreach (var secret in secrets)
        {
            if (Encoding.UTF8.GetByteCount(secret) >= 4 && text.Contains(secret, StringComparison.Ordinal))
            {
                text = text.Replace(secret, Secret.Redacted, StringComparison.Ordinal);
            }
        }
        return text;
    }
}
