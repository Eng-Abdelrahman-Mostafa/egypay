<?php

declare(strict_types=1);

namespace Egypay\Circuit;

use Illuminate\Contracts\Cache\Repository;

/**
 * Circuit state in a Laravel cache store, shared by every worker using it. Entries expire after
 * `ttl` seconds (keep it above the breaker's cooldown); {@see clear()} moves to a new key
 * generation instead of enumerating keys.
 */
final class CacheCircuitStore implements CircuitStore
{
    public function __construct(
        private readonly Repository $cache,
        private readonly string $prefix = 'egypay:circuit:',
        private readonly int $ttl = 86_400,
    ) {}

    public function get(string $owner, string $gateway): ?CircuitState
    {
        $value = $this->cache->get($this->key($owner, $gateway));

        return is_array($value) ? CircuitState::fromArray($value) : null;
    }

    public function put(string $owner, string $gateway, CircuitState $state): void
    {
        $this->cache->put($this->key($owner, $gateway), $state->toArray(), $this->ttl);
    }

    public function forget(string $owner, string $gateway): void
    {
        $this->cache->forget($this->key($owner, $gateway));
    }

    public function clear(): void
    {
        $this->cache->forever($this->prefix.'generation', $this->generation() + 1);
    }

    private function generation(): int
    {
        $generation = $this->cache->get($this->prefix.'generation');

        return is_numeric($generation) ? (int) $generation : 0;
    }

    private function key(string $owner, string $gateway): string
    {
        return $this->prefix.$this->generation().':'.hash('sha256', strlen($owner).':'.$owner.$gateway);
    }
}
