<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Exceptions\EgypayException;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use Throwable;

/**
 * The production key store: fetches signing certificates over HTTPS from allowed hosts only
 * (PayPal's documented certificate hosts by default), without following redirects, caches each
 * URL for a day, and makes at most ten uncached fetches a minute (a flood of forged certificate
 * URLs can't turn the webhook endpoint into a fetcher). The driver has already checked the URL;
 * this is a second fence.
 */
final class HttpKeyStore implements KeyStore
{
    /** PayPal's certificate hosts (live and sandbox). */
    public const PAYPAL_HOSTS = ['api.paypal.com', 'api.sandbox.paypal.com'];

    /** The largest certificate accepted, in bytes. */
    public const MAX_BYTES = 64 * 1024;

    private const FETCHES_KEY = 'egypay:keys:fetches';

    /** @var array<string, array{0: int, 1: string}> fetched keys when no Laravel cache is bound */
    private static array $memory = [];

    /** @var list<int> when the recent uncached fetches happened */
    private static array $fetches = [];

    /** @var list<string> */
    private readonly array $hosts;

    /**
     * @param  list<string>|null  $hosts  the hosts keys may come from (null: PayPal's); list the
     *                                    driver's `cert_hosts` here when it allows others
     */
    public function __construct(
        ?array $hosts = null,
        private readonly string $driver = 'paypal',
        private readonly int $ttlSeconds = 24 * 3600,
        private readonly int $perMinute = 10,
        private readonly int $timeoutSeconds = 10,
    ) {
        $this->hosts = array_values(array_map(fn (string $host) => strtolower(trim($host)), $hosts ?? self::PAYPAL_HOSTS));
    }

    public function fetch(string $url): string
    {
        $cached = $this->cached($url);
        if ($cached !== null) {
            return $cached;
        }
        if (! str_starts_with($url, 'https://')) {
            throw $this->unavailable('key URLs must be https');
        }
        $host = strtolower((string) parse_url($url, PHP_URL_HOST));
        if (! in_array($host, $this->hosts, true)) {
            throw $this->unavailable("{$host} is not an allowed key host");
        }
        if (! $this->allowFetch()) {
            throw $this->unavailable('too many key fetches; retry later');
        }
        try {
            $response = Http::withoutRedirecting()->timeout($this->timeoutSeconds)->get($url);
        } catch (Throwable $error) {
            throw $this->unavailable("fetching the signing certificate failed: {$error->getMessage()}");
        }
        if (! $response->successful()) {
            throw $this->unavailable("fetching the signing certificate answered {$response->status()}");
        }
        $bytes = $response->body();
        if (strlen($bytes) > self::MAX_BYTES) {
            throw $this->unavailable('the signing certificate is too large');
        }
        $this->store($url, $bytes);

        return $bytes;
    }

    private function unavailable(string $message): EgypayException
    {
        return EgypayException::http($this->driver, $message, false, false);
    }

    private function cacheKey(string $url): string
    {
        return 'egypay:keys:'.hash('sha256', $url);
    }

    private function cached(string $url): ?string
    {
        if (self::cacheAvailable()) {
            try {
                $value = Cache::get($this->cacheKey($url));
                if (is_string($value)) {
                    return $value;
                }
            } catch (Throwable) {
                // Fall back to this process's memory.
            }
        }
        $entry = self::$memory[$url] ?? null;

        return $entry !== null && Carbon::now()->getTimestamp() - $entry[0] < $this->ttlSeconds ? $entry[1] : null;
    }

    private function store(string $url, string $bytes): void
    {
        if (self::cacheAvailable()) {
            try {
                Cache::put($this->cacheKey($url), $bytes, $this->ttlSeconds);

                return;
            } catch (Throwable) {
                // Fall back to this process's memory.
            }
        }
        self::$memory[$url] = [Carbon::now()->getTimestamp(), $bytes];
    }

    /** Count an uncached fetch against the per-minute budget (shared through the cache when bound). */
    private function allowFetch(): bool
    {
        $now = Carbon::now()->getTimestamp();
        $fetches = self::$fetches;
        $shared = false;
        if (self::cacheAvailable()) {
            try {
                $stored = Cache::get(self::FETCHES_KEY);
                $fetches = is_array($stored) ? array_values(array_filter($stored, 'is_int')) : [];
                $shared = true;
            } catch (Throwable) {
                // Fall back to this process's count.
            }
        }
        $fetches = array_values(array_filter($fetches, fn (int $at) => $now - $at < 60));
        if (count($fetches) >= $this->perMinute) {
            return false;
        }
        $fetches[] = $now;
        self::$fetches = $fetches;
        if ($shared) {
            try {
                Cache::put(self::FETCHES_KEY, $fetches, 60);
            } catch (Throwable) {
                // The process count above still applies.
            }
        }

        return true;
    }

    private static function cacheAvailable(): bool
    {
        return function_exists('app') && app()->bound('cache');
    }
}
