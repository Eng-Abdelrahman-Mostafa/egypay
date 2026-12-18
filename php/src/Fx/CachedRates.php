<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Money\Currency;
use Illuminate\Contracts\Cache\Repository;
use Illuminate\Support\Facades\Cache;

/**
 * Wraps a {@see RateSource} with the Laravel cache: a rate found for a pair and day is reused for
 * `ttl` seconds (one hour by default) by every process sharing the cache. Misses are not cached.
 */
final class CachedRates implements RateSource
{
    public function __construct(
        private readonly RateSource $inner,
        private readonly int $ttl = 3600,
        private readonly ?Repository $cache = null,
        private readonly string $prefix = 'egypay:fx:',
    ) {}

    public function rate(Currency $from, Currency $to, string $on): ?Rate
    {
        if ($from->equals($to)) {
            return Rate::identity($from);
        }
        $cache = $this->cache ?? Cache::store();
        $key = "{$this->prefix}{$from->code}:{$to->code}:{$on}";
        $cached = $cache->get($key);
        if (is_array($cached) && isset($cached['rate'], $cached['per']) && is_string($cached['rate']) && is_string($cached['per'])) {
            return new Rate(
                $from,
                $to,
                $cached['rate'],
                $cached['per'],
                is_string($cached['on'] ?? null) ? $cached['on'] : null,
                is_string($cached['provider'] ?? null) ? $cached['provider'] : 'static',
            );
        }
        $rate = $this->inner->rate($from, $to, $on);
        if ($rate !== null) {
            $cache->put($key, ['rate' => $rate->rate, 'per' => $rate->per, 'on' => $rate->on, 'provider' => $rate->provider], $this->ttl);
        }

        return $rate;
    }
}
