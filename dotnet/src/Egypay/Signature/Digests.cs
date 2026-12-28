using System.Globalization;
using System.Security.Cryptography;
using System.Text;

namespace Egypay.Signature;

/// <summary>The digests, encodings and constant-time comparisons drivers sign and verify with.</summary>
public static class Digests
{
    private static byte[] B(string s) => Encoding.UTF8.GetBytes(s);

    public static byte[] HmacSha256(byte[] key, byte[] message) => HMACSHA256.HashData(key, message);

    public static byte[] HmacSha256(string key, string message) => HmacSha256(B(key), B(message));

    public static string HmacSha256Hex(string key, string message) => Hex(HmacSha256(key, message));

    public static string HmacSha256Hex(byte[] key, byte[] message) => Hex(HmacSha256(key, message));

    public static string HmacSha256Base64(string key, string message) => Convert.ToBase64String(HmacSha256(key, message));

    public static string HmacSha512Hex(string key, string message) => Hex(HMACSHA512.HashData(B(key), B(message)));

    public static string HmacSha512Hex(byte[] key, byte[] message) => Hex(HMACSHA512.HashData(key, message));

    public static string HmacSha3512Hex(string key, string message) => Hex(HmacSha3512(B(key), B(message)));

    public static string Sha256Hex(string message) => Hex(SHA256.HashData(B(message)));

    public static string Sha256Hex(byte[] message) => Hex(SHA256.HashData(message));

    /// <summary>Lower-case hex.</summary>
    public static string Hex(byte[] bytes) => Convert.ToHexStringLower(bytes);

    /// <summary>CRC-32 (IEEE) of bytes.</summary>
    public static uint Crc32(byte[] bytes)
    {
        var crc = 0xFFFFFFFFu;
        foreach (var b in bytes)
        {
            crc = Crc32Table[(crc ^ b) & 0xFF] ^ (crc >> 8);
        }
        return crc ^ 0xFFFFFFFFu;
    }

    private static readonly uint[] Crc32Table = BuildCrc32Table();

    private static uint[] BuildCrc32Table()
    {
        var table = new uint[256];
        for (uint n = 0; n < 256; n++)
        {
            var c = n;
            for (var k = 0; k < 8; k++)
            {
                c = (c & 1) != 0 ? 0xEDB88320u ^ (c >> 1) : c >> 1;
            }
            table[n] = c;
        }
        return table;
    }

    /// <summary>HMAC-SHA3-512 (the platform's when supported, else a managed Keccak).</summary>
    public static byte[] HmacSha3512(byte[] key, byte[] message)
    {
        if (HMACSHA3_512.IsSupported)
        {
            return HMACSHA3_512.HashData(key, message);
        }
        const int block = 72;
        if (key.Length > block)
        {
            key = Keccak.Sha3_512(key);
        }
        var padded = new byte[block];
        key.CopyTo(padded, 0);
        var inner = new byte[block + message.Length];
        var outer = new byte[block + 64];
        for (var i = 0; i < block; i++)
        {
            inner[i] = (byte)(padded[i] ^ 0x36);
            outer[i] = (byte)(padded[i] ^ 0x5c);
        }
        message.CopyTo(inner, block);
        Keccak.Sha3_512(inner).CopyTo(outer, block);
        return Keccak.Sha3_512(outer);
    }

    /// <summary>Byte-equal in constant time (for equal lengths).</summary>
    public static bool ConstantTimeEq(byte[] a, byte[] b) => a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);

    /// <summary>Strings equal in constant time (UTF-8 bytes).</summary>
    public static bool ConstantTimeEq(string a, string b) => ConstantTimeEq(B(a), B(b));

    /// <summary>Hex digests equal, case- and whitespace-insensitive; an empty received value never matches.</summary>
    public static bool HexEq(string expected, string received)
    {
        var e = expected.Trim().ToLowerInvariant();
        var r = received.Trim().ToLowerInvariant();
        return r.Length > 0 && ConstantTimeEq(e, r);
    }

    /// <summary>Exact equality (received trimmed); an empty received value never matches.</summary>
    public static bool ExactEq(string expected, string received)
    {
        var r = received.Trim();
        return r.Length > 0 && ConstantTimeEq(expected, r);
    }

    private static bool IsAlnum(byte c) => c is (>= 0x30 and <= 0x39) or (>= 0x61 and <= 0x7a) or (>= 0x41 and <= 0x5a);

    /// <summary>RFC 3986 percent-encoding of the UTF-8 bytes (unreserved characters kept).</summary>
    public static string Rfc3986(string value)
    {
        var sb = new StringBuilder();
        foreach (var c in B(value))
        {
            if (IsAlnum(c) || c is 0x2d or 0x5f or 0x2e or 0x7e)
            {
                sb.Append((char)c);
            }
            else
            {
                sb.Append('%').Append(c.ToString("X2", CultureInfo.InvariantCulture));
            }
        }
        return sb.ToString();
    }

    /// <summary>PHP's urlencode(): spaces as '+', <c>-_.</c> and alphanumerics kept.</summary>
    public static string PhpUrlEncode(string value)
    {
        var sb = new StringBuilder();
        foreach (var c in B(value))
        {
            if (IsAlnum(c) || c is 0x2d or 0x5f or 0x2e)
            {
                sb.Append((char)c);
            }
            else if (c == 0x20)
            {
                sb.Append('+');
            }
            else
            {
                sb.Append('%').Append(c.ToString("X2", CultureInfo.InvariantCulture));
            }
        }
        return sb.ToString();
    }
}

/// <summary>A managed SHA3-512 (FIPS 202) for platforms whose crypto library lacks it.</summary>
internal static class Keccak
{
    private static readonly ulong[] RoundConstants =
    [
        0x0000000000000001UL, 0x0000000000008082UL, 0x800000000000808aUL, 0x8000000080008000UL,
        0x000000000000808bUL, 0x0000000080000001UL, 0x8000000080008081UL, 0x8000000000008009UL,
        0x000000000000008aUL, 0x0000000000000088UL, 0x0000000080008009UL, 0x000000008000000aUL,
        0x000000008000808bUL, 0x800000000000008bUL, 0x8000000000008089UL, 0x8000000000008003UL,
        0x8000000000008002UL, 0x8000000000000080UL, 0x000000000000800aUL, 0x800000008000000aUL,
        0x8000000080008081UL, 0x8000000000008080UL, 0x0000000080000001UL, 0x8000000080008008UL,
    ];

    private static readonly int[] Rotations =
    [
        0, 1, 62, 28, 27, 36, 44, 6, 55, 20, 3, 10, 43, 25, 39, 41, 45, 15, 21, 8, 18, 2, 61, 56, 14,
    ];

    public static byte[] Sha3_512(byte[] message)
    {
        if (SHA3_512.IsSupported)
        {
            return SHA3_512.HashData(message);
        }
        const int rate = 72;
        var state = new ulong[25];
        var padded = new byte[(message.Length / rate + 1) * rate];
        message.CopyTo(padded, 0);
        padded[message.Length] ^= 0x06;
        padded[^1] ^= 0x80;
        for (var offset = 0; offset < padded.Length; offset += rate)
        {
            for (var i = 0; i < rate / 8; i++)
            {
                state[i] ^= BitConverter.ToUInt64(padded, offset + i * 8);
            }
            Permute(state);
        }
        var output = new byte[64];
        for (var i = 0; i < 8; i++)
        {
            BitConverter.GetBytes(state[i]).CopyTo(output, i * 8);
        }
        return output;
    }

    private static void Permute(ulong[] a)
    {
        var c = new ulong[5];
        var b = new ulong[25];
        for (var round = 0; round < 24; round++)
        {
            for (var x = 0; x < 5; x++)
            {
                c[x] = a[x] ^ a[x + 5] ^ a[x + 10] ^ a[x + 15] ^ a[x + 20];
            }
            for (var x = 0; x < 5; x++)
            {
                var d = c[(x + 4) % 5] ^ ulong.RotateLeft(c[(x + 1) % 5], 1);
                for (var y = 0; y < 25; y += 5)
                {
                    a[y + x] ^= d;
                }
            }
            for (var x = 0; x < 5; x++)
            {
                for (var y = 0; y < 5; y++)
                {
                    var index = x + 5 * y;
                    b[y + 5 * ((2 * x + 3 * y) % 5)] = ulong.RotateLeft(a[index], Rotations[index]);
                }
            }
            for (var y = 0; y < 25; y += 5)
            {
                for (var x = 0; x < 5; x++)
                {
                    a[y + x] = b[y + x] ^ (~b[y + (x + 1) % 5] & b[y + (x + 2) % 5]);
                }
            }
            a[0] ^= RoundConstants[round];
        }
    }
}
