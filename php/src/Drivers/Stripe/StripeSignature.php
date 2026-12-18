<?php

declare(strict_types=1);

namespace Egypay\Drivers\Stripe;

use Egypay\Exceptions\EgypayException;
use Egypay\Signature\Signature;

/** The `Stripe-Signature` header: `t=<unix seconds>,v1=<HMAC-SHA256 of "{t}.{raw body}">`. */
final class StripeSignature
{
    /** The webhook signature header. */
    public const HEADER = 'stripe-signature';

    /** The replay window, in seconds (Stripe's libraries use 300). */
    public const DEFAULT_TOLERANCE = 300;

    /** The string a webhook is signed over: `"{t}.{raw body}"`. */
    public static function signedPayload(string $timestamp, string $body): string
    {
        return $timestamp.'.'.$body;
    }

    /** A `Stripe-Signature` header for `$body` signed at `$timestamp` with `$secret`. */
    public static function header(string $secret, int $timestamp, string $body): string
    {
        $t = (string) $timestamp;

        return "t={$t},v1=".Signature::hmacSha256Hex($secret, self::signedPayload($t, $body));
    }

    /**
     * The timestamp and the `v1` signatures of a header (`v0` and other entries are ignored);
     * null without a numeric `t`, an empty list without any `v1`.
     *
     * @return array{0: string, 1: list<string>}|null
     */
    public static function parse(string $header): ?array
    {
        $timestamp = null;
        $signatures = [];
        foreach (explode(',', $header) as $part) {
            $part = trim($part);
            $at = strpos($part, '=');
            if ($at === false) {
                continue;
            }
            $key = substr($part, 0, $at);
            $value = substr($part, $at + 1);
            if ($key === 't' && $value !== '' && ctype_digit($value)) {
                $timestamp = $value;
            } elseif ($key === 'v1' && $value !== '') {
                $signatures[] = strtolower($value);
            }
        }

        return $timestamp === null ? null : [$timestamp, $signatures];
    }

    /**
     * Verify a header over `$body` with any of `$secrets` at `$now` (unix seconds), refusing
     * timestamps more than `$tolerance` seconds away in either direction (0: no check). Returns
     * the signed timestamp.
     *
     * @param  list<string>  $secrets
     *
     * @throws EgypayException missing_signature, invalid_signature or stale_callback
     */
    public static function verify(string $driver, ?string $header, string $body, array $secrets, int $now, int $tolerance): int
    {
        if ($header === null || trim($header) === '') {
            throw EgypayException::missingSignature($driver);
        }
        $parsed = self::parse($header);
        if ($parsed === null) {
            throw EgypayException::invalidSignature($driver);
        }
        [$timestamp, $signatures] = $parsed;
        if ($signatures === []) {
            throw EgypayException::missingSignature($driver);
        }
        $payload = self::signedPayload($timestamp, $body);
        $matched = false;
        foreach ($secrets as $secret) {
            if ($secret === '') {
                continue;
            }
            $expected = Signature::hmacSha256Hex($secret, $payload);
            foreach ($signatures as $candidate) {
                if (Signature::hexEq($expected, $candidate)) {
                    $matched = true;
                }
            }
        }
        if (! $matched) {
            throw EgypayException::invalidSignature($driver);
        }
        $digits = ltrim($timestamp, '0');
        $digits = $digits === '' ? '0' : $digits;
        if (strlen($digits) > 19 || (strlen($digits) === 19 && strcmp($digits, (string) PHP_INT_MAX) > 0)) {
            throw EgypayException::invalidSignature($driver);
        }
        $signedAt = (int) $digits;
        if ($tolerance > 0 && abs($now - $signedAt) > $tolerance) {
            throw EgypayException::staleCallback($driver);
        }

        return $signedAt;
    }
}
