<?php

declare(strict_types=1);

namespace Egypay\Drivers\PayPal;

use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Illuminate\Support\Carbon;
use OpenSSLAsymmetricKey;
use Throwable;

/**
 * PayPal's webhook signature: RSA-SHA256 (PKCS#1 v1.5) over
 * `{transmission_id}|{transmission_time}|{webhook_id}|{crc32(raw body)}`, with the certificate
 * named by `paypal-cert-url` (fetched only from an allowed PayPal host and path).
 */
final class PayPalSignature
{
    /** The signing algorithm PayPal names in `paypal-auth-algo`. */
    public const AUTH_ALGO = 'SHA256withRSA';

    /** The webhook id the Webhooks Simulator signs with. */
    public const SIMULATOR_WEBHOOK_ID = 'WEBHOOK_ID';

    /** The default transmission-time window, in seconds (4 days: deliveries are retried for 3). */
    public const DEFAULT_TOLERANCE = 4 * 24 * 3600;

    /** The path every PayPal signing certificate lives under. */
    public const CERT_PATH = '/v1/notifications/certs/CERT-';

    /** The CRC-32 (IEEE) of the raw body as the unsigned decimal PayPal's signed message writes. */
    public static function crc32(string $body): string
    {
        return sprintf('%u', crc32($body));
    }

    /** The message PayPal signs. */
    public static function signedMessage(string $transmissionId, string $transmissionTime, string $webhookId, string $body): string
    {
        return "{$transmissionId}|{$transmissionTime}|{$webhookId}|".self::crc32($body);
    }

    /**
     * The certificate URL rebuilt from its host and path, when it is `https`, on an allowed host
     * and on PayPal's certificate path (no port, query, fragment or user info); null otherwise:
     * nothing is fetched.
     *
     * @param  list<string>  $hosts
     */
    public static function trustedCertUrl(string $url, array $hosts): ?string
    {
        if (preg_match('/[\s\x00-\x1f\x7f\\\\?#@]/', $url) === 1) {
            return null;
        }
        $parts = parse_url($url);
        if (! is_array($parts)
            || strtolower($parts['scheme'] ?? '') !== 'https'
            || isset($parts['port']) || isset($parts['query']) || isset($parts['fragment'])
            || isset($parts['user']) || isset($parts['pass'])
            || ! isset($parts['host'], $parts['path'])) {
            return null;
        }
        if (! str_starts_with(strtolower($url), 'https://')) {
            return null;
        }
        $host = strtolower($parts['host']);
        $allowed = false;
        foreach ($hosts as $candidate) {
            if (strtolower($candidate) === $host) {
                $allowed = true;
            }
        }
        if (! $allowed || ! str_starts_with($parts['path'], self::CERT_PATH)) {
            return null;
        }
        $name = substr($parts['path'], strlen(self::CERT_PATH));
        if ($name === '' || preg_match('/^[A-Za-z0-9_-]+$/', $name) !== 1) {
            return null;
        }

        return "https://{$host}{$parts['path']}";
    }

    /**
     * The hosts a certificate may come from: `cert_hosts`, or PayPal's own for the mode.
     *
     * @return list<string>
     */
    public static function certHosts(DriverConfig $config): array
    {
        $list = $config->get('cert_hosts');
        if ($list === null) {
            return [$config->mode === Mode::Live ? 'api.paypal.com' : 'api.sandbox.paypal.com'];
        }

        return array_values(array_filter(array_map(fn (string $host) => strtolower(trim($host)), explode(',', $list)), fn (string $host) => $host !== ''));
    }

    /** Verify a base64 signature over `$message` with the RSA key (2048 to 8192 bits) of a PEM or DER certificate. */
    public static function verifyRsa(string $certificate, string $message, string $signature): bool
    {
        $key = self::publicKey($certificate);
        $decoded = base64_decode(trim($signature), true);
        if ($key === null || $decoded === false || $decoded === '') {
            return false;
        }

        return openssl_verify($message, $decoded, $key, OPENSSL_ALGO_SHA256) === 1;
    }

    /** The unix seconds of an RFC 3339 transmission time, or null. */
    public static function parseTime(string $time): ?int
    {
        $time = trim($time);
        if (preg_match('/^\d{4}-\d{2}-\d{2}[Tt ]\d{2}:\d{2}:\d{2}(\.\d+)?([Zz]|[+-]\d{2}:\d{2})$/', $time) !== 1) {
            return null;
        }
        try {
            return Carbon::parse($time)->getTimestamp();
        } catch (Throwable) {
            return null;
        }
    }

    private static function publicKey(string $certificate): ?OpenSSLAsymmetricKey
    {
        if (! str_starts_with($certificate, '-----BEGIN')) {
            $certificate = "-----BEGIN CERTIFICATE-----\n".chunk_split(base64_encode($certificate), 64, "\n")."-----END CERTIFICATE-----\n";
        }
        $x509 = @openssl_x509_read($certificate);
        if ($x509 === false) {
            return null;
        }
        $key = openssl_pkey_get_public($x509);
        if ($key === false) {
            return null;
        }
        $details = openssl_pkey_get_details($key);
        if (! is_array($details) || ($details['type'] ?? null) !== OPENSSL_KEYTYPE_RSA || $details['bits'] < 2048 || $details['bits'] > 8192) {
            return null;
        }

        return $key;
    }
}
