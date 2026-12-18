<?php

declare(strict_types=1);

namespace Egypay\Circuit;

/** Circuit state in this process only. */
final class InMemoryCircuitStore implements CircuitStore
{
    /** @var array<string, CircuitState> */
    private array $states = [];

    public function get(string $owner, string $gateway): ?CircuitState
    {
        return $this->states[self::key($owner, $gateway)] ?? null;
    }

    public function put(string $owner, string $gateway, CircuitState $state): void
    {
        $this->states[self::key($owner, $gateway)] = $state;
    }

    public function forget(string $owner, string $gateway): void
    {
        unset($this->states[self::key($owner, $gateway)]);
    }

    public function clear(): void
    {
        $this->states = [];
    }

    private static function key(string $owner, string $gateway): string
    {
        return strlen($owner).':'.$owner.$gateway;
    }
}
