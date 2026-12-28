using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Unicode;
using Egypay.Gateway;

namespace Egypay.Settings;

/// <summary>The ciphers Laravel's encrypter supports.</summary>
public enum Cipher
{
    /// <summary><c>aes-128-cbc</c>.</summary>
    Aes128Cbc,

    /// <summary><c>aes-256-cbc</c>, Laravel's default cipher.</summary>
    Aes256Cbc,

    /// <summary><c>aes-128-gcm</c>.</summary>
    Aes128Gcm,

    /// <summary><c>aes-256-gcm</c>.</summary>
    Aes256Gcm,
}

/// <summary>Cipher names and sizes.</summary>
public static class Ciphers
{
    /// <summary>The cipher's name as APP_CIPHER holds it (<c>aes-256-cbc</c>).</summary>
    public static string Wire(this Cipher c) => c switch
    {
        Cipher.Aes128Cbc => "aes-128-cbc",
        Cipher.Aes256Cbc => "aes-256-cbc",
        Cipher.Aes128Gcm => "aes-128-gcm",
        _ => "aes-256-gcm",
    };

    /// <summary>Parse a cipher name (any case), as APP_CIPHER holds it. An unknown name is a config error.</summary>
    public static Cipher Parse(string name) => name.ToLowerInvariant() switch
    {
        "aes-128-cbc" => Cipher.Aes128Cbc,
        "aes-256-cbc" => Cipher.Aes256Cbc,
        "aes-128-gcm" => Cipher.Aes128Gcm,
        "aes-256-gcm" => Cipher.Aes256Gcm,
        _ => throw Errors.Config(
            $"the cipher `{name}` isn't supported; supported ciphers are: aes-128-cbc, aes-256-cbc, aes-128-gcm, aes-256-gcm"),
    };

    /// <summary>The cipher's key length in bytes.</summary>
    public static int KeySize(this Cipher c) => c is Cipher.Aes128Cbc or Cipher.Aes128Gcm ? 16 : 32;

    internal static bool IsAead(this Cipher c) => c is Cipher.Aes128Gcm or Cipher.Aes256Gcm;

    internal static int IvSize(this Cipher c) => c.IsAead() ? 12 : 16;
}

/// <summary>
/// Decrypts (and encrypts) values the way Laravel's Crypt facade does.
/// </summary>
/// <remarks>
/// <c>Crypt::encrypt($value)</c> serializes the value with PHP's serialize() and encrypts it with
/// the application key: AES-256-CBC (or the configured cipher) with a random IV, a SHA-256 HMAC over
/// <c>base64(iv) . base64(ciphertext)</c>, and the envelope
/// <c>base64(json({"iv", "value", "mac", "tag"}))</c>. <c>Crypt::encryptString($value)</c> skips the
/// serialization. spatie/laravel-settings stores encrypted properties with <c>Crypt::encrypt</c>.
/// Decryption tries the current key first and then each previous key (key rotation); encryption
/// always uses the current key. The MAC is compared in constant time.
/// </remarks>
public sealed class Crypt
{
    // Laravel's own decrypt messages, kept word for word.
    private const string InvalidPayload = "The payload is invalid.";
    private const string InvalidMac = "The MAC is invalid.";
    private const string Failed = "Could not decrypt the data.";

    private readonly byte[][] _keys;

    private Crypt(byte[][] keys, Cipher cipher)
    {
        _keys = keys;
        Cipher = cipher;
    }

    /// <summary>The cipher in use.</summary>
    public Cipher Cipher { get; }

    /// <summary>
    /// A Crypt with key (<c>base64:…</c> as in APP_KEY, or the raw key) and AES-256-CBC, Laravel's
    /// default cipher. previous are older keys still accepted for decryption. A key of the wrong
    /// size or with bad base64 is a config error.
    /// </summary>
    public static Crypt Create(string key, params string[] previous) => Create(key, Cipher.Aes256Cbc, previous);

    /// <summary>A Crypt with key, cipher and previous keys.</summary>
    public static Crypt Create(string key, Cipher cipher, params string[] previous)
    {
        byte[] current;
        try
        {
            current = ParseKey(cipher, key);
        }
        catch (FormatException e)
        {
            throw Errors.Config("invalid encryption key: " + e.Message);
        }
        var keys = new List<byte[]> { current };
        for (var i = 0; i < previous.Length; i++)
        {
            try
            {
                keys.Add(ParseKey(cipher, previous[i]));
            }
            catch (FormatException)
            {
                throw Errors.Config(
                    $"invalid encryption key: key {(i + 1).ToString(CultureInfo.InvariantCulture)} of `APP_PREVIOUS_KEYS` isn't a valid {cipher.Wire().ToUpperInvariant()} key");
            }
        }
        return new Crypt([.. keys], cipher);
    }

    /// <summary>
    /// The application's Crypt: APP_KEY, APP_PREVIOUS_KEYS (comma-separated) and APP_CIPHER
    /// (default aes-256-cbc), read through env (default: the process environment). No key is a
    /// config error.
    /// </summary>
    public static Crypt FromEnv(Func<string, string?>? env = null)
    {
        env ??= Environment.GetEnvironmentVariable;
        var key = env("APP_KEY") ?? "";
        if (key.Length == 0)
        {
            throw Errors.Config("the application key can't be used: no application encryption key has been specified");
        }
        var cipher = Cipher.Aes256Cbc;
        var name = SettingsJson.TrimSpace(env("APP_CIPHER") ?? "");
        if (name.Length > 0)
        {
            cipher = Ciphers.Parse(name);
        }
        var previous = new List<string>();
        foreach (var p in (env("APP_PREVIOUS_KEYS") ?? "").Split(','))
        {
            var t = SettingsJson.TrimSpace(p);
            if (t.Length > 0)
            {
                previous.Add(t);
            }
        }
        return Create(key, cipher, [.. previous]);
    }

    /// <summary>A new random key for the cipher, as <c>base64:…</c>.</summary>
    public static string GenerateKey(Cipher cipher) =>
        "base64:" + Convert.ToBase64String(RandomNumberGenerator.GetBytes(cipher.KeySize()));

    /// <summary>Names the cipher, never the keys.</summary>
    public override string ToString() => $"Crypt({Cipher.Wire().ToUpperInvariant()})";

    /// <summary>
    /// Decrypt a <c>Crypt::encrypt</c> payload and unserialize the PHP value inside (see
    /// <see cref="Php.Unserialize"/> for the values it returns).
    /// </summary>
    /// <remarks>
    /// An invalid payload, one tampered with (bad MAC) or encrypted with another key, or one holding a
    /// PHP value other than a scalar or an array of scalars and arrays, is a config error.
    /// </remarks>
    public JsonNode? Decrypt(string payload) => Php.Unserialize(DecryptString(payload));

    /// <summary>Decrypt a <c>Crypt::encryptString</c> payload. Errors as <see cref="Decrypt"/>.</summary>
    public string DecryptString(string payload)
    {
        try
        {
            return DecryptRaw(payload);
        }
        catch (CryptoFailure e)
        {
            throw Errors.Config("cannot decrypt a value: " + e.Message);
        }
    }

    /// <summary>Encrypt like <c>Crypt::encrypt($value)</c>: see <see cref="Php.Serialize"/> for the values it takes.</summary>
    public string Encrypt(JsonNode? value) => EncryptString(Php.Serialize(value));

    /// <summary>Encrypt like <c>Crypt::encryptString($value)</c>.</summary>
    public string EncryptString(string value)
    {
        var iv = RandomNumberGenerator.GetBytes(Cipher.IvSize());
        var key = _keys[0];
        var plain = Encoding.UTF8.GetBytes(value);
        byte[] ciphertext;
        var tag = Array.Empty<byte>();
        if (Cipher.IsAead())
        {
            ciphertext = new byte[plain.Length];
            tag = new byte[16];
            using var gcm = new AesGcm(key, 16);
            gcm.Encrypt(iv, plain, ciphertext, tag);
        }
        else
        {
            using var aes = Aes.Create();
            aes.Key = key;
            ciphertext = aes.EncryptCbc(plain, iv, PaddingMode.PKCS7);
        }
        var ivText = Convert.ToBase64String(iv);
        var valueText = Convert.ToBase64String(ciphertext);
        var mac = Cipher.IsAead() ? "" : Convert.ToHexStringLower(Sign(key, ivText, valueText));
        // Base64 and hex need no JSON escaping.
        var envelope = $"{{\"iv\":\"{ivText}\",\"value\":\"{valueText}\",\"mac\":\"{mac}\",\"tag\":\"{Convert.ToBase64String(tag)}\"}}";
        return Convert.ToBase64String(Encoding.UTF8.GetBytes(envelope));
    }

    private static byte[] ParseKey(Cipher c, string key)
    {
        var raw = Encoding.UTF8.GetBytes(key);
        if (key.StartsWith("base64:", StringComparison.Ordinal))
        {
            raw = SettingsJson.StrictBase64(key[7..]) ?? throw new FormatException("the application encryption key isn't valid base64");
        }
        if (raw.Length != c.KeySize())
        {
            throw new FormatException(
                $"the application encryption key is {raw.Length.ToString(CultureInfo.InvariantCulture)} bytes, but {c.Wire().ToUpperInvariant()} needs {c.KeySize().ToString(CultureInfo.InvariantCulture)}");
        }
        return raw;
    }

    private static byte[] Sign(byte[] key, string iv, string value) =>
        HMACSHA256.HashData(key, Encoding.UTF8.GetBytes(iv + value));

    private sealed record Envelope(string Iv, string Value, string Mac, string Tag);

    /// <summary>Read <c>base64(json({"iv", "value", "mac", "tag"}))</c>: iv, value and mac required strings, tag optional.</summary>
    private static Envelope? DecodeEnvelope(string payload)
    {
        var data = SettingsJson.StrictBase64(SettingsJson.TrimSpace(payload));
        if (data is null)
        {
            return null;
        }
        var fields = ReadObject(Encoding.UTF8.GetString(data));
        if (fields is null)
        {
            return null;
        }
        string? Str(string name, bool required)
        {
            if (!fields.TryGetValue(name, out var v))
            {
                return required ? null : "";
            }
            return v.ValueKind == JsonValueKind.String ? v.GetString() : null;
        }
        var iv = Str("iv", true);
        var value = Str("value", true);
        var mac = Str("mac", true);
        var tag = Str("tag", false);
        return iv is null || value is null || mac is null || tag is null ? null : new Envelope(iv, value, mac, tag);
    }

    /// <summary>The members of a JSON object (a repeated key keeps its last value); null when the text isn't one.</summary>
    internal static Dictionary<string, JsonElement>? ReadObject(string text)
    {
        try
        {
            using var doc = JsonDocument.Parse(text, new JsonDocumentOptions { MaxDepth = 256 });
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                return null;
            }
            var fields = new Dictionary<string, JsonElement>(StringComparer.Ordinal);
            foreach (var p in doc.RootElement.EnumerateObject())
            {
                fields[p.Name] = p.Value.Clone();
            }
            return fields;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private string DecryptRaw(string payload)
    {
        var c = Cipher;
        var e = DecodeEnvelope(payload) ?? throw new CryptoFailure(InvalidPayload);
        var iv = SettingsJson.StrictBase64(e.Iv);
        var ciphertext = SettingsJson.StrictBase64(e.Value);
        var tag = SettingsJson.StrictBase64(e.Tag);
        if (iv is null || ciphertext is null || tag is null || iv.Length != c.IvSize())
        {
            throw new CryptoFailure(InvalidPayload);
        }
        byte[]? plain = null;
        if (c.IsAead())
        {
            if (tag.Length != 16)
            {
                throw new CryptoFailure(Failed);
            }
            foreach (var key in _keys)
            {
                try
                {
                    var out_ = new byte[ciphertext.Length];
                    using var gcm = new AesGcm(key, 16);
                    gcm.Decrypt(iv, ciphertext, tag, out_);
                    plain = out_;
                    break;
                }
                catch (CryptographicException)
                {
                    // the next key
                }
            }
            if (plain is null)
            {
                throw new CryptoFailure(Failed);
            }
        }
        else
        {
            if (tag.Length != 0)
            {
                throw new CryptoFailure(Failed);
            }
            byte[]? found = null;
            if (IsHexPairs(e.Mac))
            {
                var mac = Convert.FromHexString(e.Mac);
                foreach (var k in _keys)
                {
                    var expected = Sign(k, e.Iv, e.Value);
                    if (expected.Length == mac.Length && CryptographicOperations.FixedTimeEquals(expected, mac))
                    {
                        found = k;
                        break;
                    }
                }
            }
            if (found is null)
            {
                throw new CryptoFailure(InvalidMac);
            }
            plain = CbcDecrypt(found, iv, ciphertext) ?? throw new CryptoFailure(Failed);
        }
        if (!Utf8.IsValid(plain))
        {
            throw new CryptoFailure(Failed);
        }
        return Encoding.UTF8.GetString(plain);
    }

    private static bool IsHexPairs(string s) => s.Length % 2 == 0 && s.All(char.IsAsciiHexDigit);

    /// <summary>Decrypt and remove PKCS#7 padding; null for a bad length or padding.</summary>
    private static byte[]? CbcDecrypt(byte[] key, byte[] iv, byte[] ciphertext)
    {
        if (ciphertext.Length == 0 || ciphertext.Length % 16 != 0)
        {
            return null;
        }
        using var aes = Aes.Create();
        aes.Key = key;
        var out_ = aes.DecryptCbc(ciphertext, iv, PaddingMode.None);
        var pad = out_[^1];
        if (pad == 0 || pad > 16)
        {
            return null;
        }
        for (var i = out_.Length - pad; i < out_.Length; i++)
        {
            if (out_[i] != pad)
            {
                return null;
            }
        }
        return out_[..^pad];
    }

    private sealed class CryptoFailure(string message) : Exception(message);
}
