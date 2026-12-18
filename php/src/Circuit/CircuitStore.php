<?php

declare(strict_types=1);

namespace Egypay\Circuit;

/** Where a circuit breaker keeps its state, per owner (`''` central, a tenant id) and gateway. */
interface CircuitStore
{
    public function get(string $owner, string $gateway): ?CircuitState;

    public function put(string $owner, string $gateway, CircuitState $state): void;

    public function forget(string $owner, string $gateway): void;

    /** Close every circuit. */
    public function clear(): void;
}
