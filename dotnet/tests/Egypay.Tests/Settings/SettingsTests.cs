using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Settings;
using Xunit;

namespace Egypay.Tests.Settings;

/// <summary>What the vectors don't pin: encryption round trips, key rotation and PHP edge cases.</summary>
public sealed class SettingsTests
{
    [Theory]
    [InlineData(Cipher.Aes128Cbc)]
    [InlineData(Cipher.Aes256Cbc)]
    [InlineData(Cipher.Aes128Gcm)]
    [InlineData(Cipher.Aes256Gcm)]
    public void EncryptRoundTrips(Cipher cipher)
    {
        var crypt = Crypt.Create(Crypt.GenerateKey(cipher), cipher);
        Assert.Equal("plain-secret", crypt.DecryptString(crypt.EncryptString("plain-secret")));
        var value = JsonNode.Parse("""{"merchant_id":"MID-1","ids":[10,20],"rate":1.5,"on":true,"none":null}""");
        Assert.Equal(Json.Encode(value, sortKeys: false), Json.Encode(crypt.Decrypt(crypt.Encrypt(value)), sortKeys: false));
        Assert.True(Credentials.LooksEncrypted(crypt.EncryptString("x")));
    }

    [Fact]
    public void PreviousKeysDecryptButNeverEncrypt()
    {
        var old = Crypt.GenerateKey(Cipher.Aes256Cbc);
        var payload = Crypt.Create(old).EncryptString("rotated");
        var rotated = Crypt.Create(Crypt.GenerateKey(Cipher.Aes256Cbc), old);
        Assert.Equal("rotated", rotated.DecryptString(payload));
        var e = Assert.Throws<EgypayException>(() => Crypt.Create(Crypt.GenerateKey(Cipher.Aes256Cbc)).DecryptString(payload));
        Assert.Equal(ErrorCode.Config, e.Code);
        Assert.Contains("The MAC is invalid.", e.Detail, StringComparison.Ordinal);
    }

    [Fact]
    public void BadKeysAreConfigErrors()
    {
        Assert.Equal(ErrorCode.Config, Assert.Throws<EgypayException>(() => Crypt.Create("base64:short")).Code);
        Assert.Equal(ErrorCode.Config, Assert.Throws<EgypayException>(() => Crypt.Create(new string('k', 32), "bad")).Code);
        Assert.Equal(ErrorCode.Config, Assert.Throws<EgypayException>(() => Crypt.FromEnv(_ => null)).Code);
        Assert.Equal("Crypt(AES-256-CBC)", Crypt.Create(new string('k', 32)).ToString());
    }

    [Theory]
    [InlineData("a:2:{i:1;s:1:\"a\";i:0;s:1:\"b\";}", "{\"1\":\"a\",\"0\":\"b\"}")]
    [InlineData("a:3:{s:1:\"x\";i:1;s:1:\"y\";i:2;s:1:\"x\";i:3;}", "{\"x\":3,\"y\":2}")]
    [InlineData("d:-0;", "-0.0")]
    [InlineData("i:+7;", "7")]
    public void UnserializeEdges(string input, string json) =>
        Assert.Equal(json, Json.Encode(Php.Unserialize(input), sortKeys: false));

    [Theory]
    [InlineData("i:9223372036854775808;")]
    [InlineData("d:INF;")]
    [InlineData("b:2;")]
    [InlineData("r:1;")]
    [InlineData("s:2:\"\u00e9\";x")]
    public void UnserializeRefuses(string input) =>
        Assert.Equal(ErrorCode.Config, Assert.Throws<EgypayException>(() => Php.Unserialize(input)).Code);

    [Theory]
    [InlineData("1.5", "d:1.5;")]
    [InlineData("1e20", "d:100000000000000000000;")]
    [InlineData("18446744073709551615", "d:18446744073709552000;")]
    [InlineData("-9223372036854775808", "i:-9223372036854775808;")]
    public void SerializeNumbers(string number, string serialized) =>
        Assert.Equal(serialized, Php.Serialize(Json.Number(number)));
}
