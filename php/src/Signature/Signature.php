<?php

declare(strict_types=1);

namespace Egypay\Signature;

/** The shared digests, constant-time comparisons and encodings every driver builds on. */
final class Signature
{
    public static function hmacSha256(string $key, string $message): string
    {
        return hash_hmac('sha256', $message, $key, true);
    }

    public static function hmacSha256Hex(string $key, string $message): string
    {
        return hash_hmac('sha256', $message, $key);
    }

    public static function hmacSha256Base64(string $key, string $message): string
    {
        return base64_encode(hash_hmac('sha256', $message, $key, true));
    }

    public static function hmacSha512Hex(string $key, string $message): string
    {
        return hash_hmac('sha512', $message, $key);
    }

    public static function hmacSha3_512Hex(string $key, string $message): string
    {
        return hash_hmac('sha3-512', $message, $key);
    }

    public static function sha256Hex(string $message): string
    {
        return hash('sha256', $message);
    }

    public static function constantTimeEq(string $a, string $b): bool
    {
        return strlen($a) === strlen($b) && hash_equals($a, $b);
    }

    /** Hex digests compared case-insensitively, trimmed; an empty received value never matches. */
    public static function hexEq(string $expected, string $received): bool
    {
        $expected = strtolower(trim($expected));
        $received = strtolower(trim($received));

        return $received !== '' && self::constantTimeEq($expected, $received);
    }

    /** Exact comparison of a received value (trimmed); an empty received value never matches. */
    public static function exactEq(string $expected, string $received): bool
    {
        $received = trim($received);

        return $received !== '' && self::constantTimeEq($expected, $received);
    }

    /** RFC 3986 percent-encoding (unreserved characters kept, `%XX` upper case). */
    public static function rfc3986(string $value): string
    {
        return rawurlencode($value);
    }

    /** PHP's `urlencode` (spaces as `+`). */
    public static function phpUrlencode(string $value): string
    {
        return urlencode($value);
    }
}
