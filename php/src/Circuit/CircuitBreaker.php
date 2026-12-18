<?php

declare(strict_types=1);

namespace Egypay\Circuit;

use Closure;
use Egypay\Exceptions\EgypayException;
use Illuminate\Support\Carbon;
use Throwable;

/**
 * Per-(owner, gateway) circuit breaker: `threshold` consecutive outages (transport failures and
 * server errors, {@see EgypayException::isOutage()}) open the circuit for `cooldown`; while open
 * the gateway is skipped without a request. After the cooldown one request is let through; a
 * success closes the circuit, a failure opens it again. A refusal (bad request, declined) says
 * nothing about the gateway's health and resets the count.
 */
final class CircuitBreaker
{
    private readonly CircuitStore $store;

    /** @var Closure(): int */
    private readonly Closure $clock;

    private readonly int $cooldownMs;

    /**
     * A breaker; `threshold = 0` disables it.
     *
     * @param  int|float  $cooldown  seconds the circuit stays open
     * @param  ?CircuitStore  $store  where the state lives (default: this process)
     * @param  ?Closure(): int  $clock  the time in milliseconds (default: the application clock)
     */
    public function __construct(
        private readonly int $threshold,
        int|float $cooldown,
        ?CircuitStore $store = null,
        ?Closure $clock = null,
    ) {
        $this->cooldownMs = max(0, (int) round($cooldown * 1000));
        $this->store = $store ?? new InMemoryCircuitStore;
        $this->clock = $clock ?? fn (): int => (int) Carbon::now()->getPreciseTimestamp(3);
    }

    public function threshold(): int
    {
        return $this->threshold;
    }

    /** Whether `gateway` of `owner` (a tenant id, `''` for central) may be called now. */
    public function isClosed(string $owner, string $gateway): bool
    {
        if ($this->threshold <= 0) {
            return true;
        }
        $state = $this->store->get($owner, $gateway);
        if ($state === null || $state->openUntil === null) {
            return true;
        }
        if (($this->clock)() < $state->openUntil) {
            return false;
        }
        // Half open: let one request through; its outcome decides.
        $this->store->put($owner, $gateway, new CircuitState(max(0, $this->threshold - 1), null));

        return true;
    }

    /** Record the outcome of a call: null for a success, the error otherwise. */
    public function record(string $owner, string $gateway, ?Throwable $error = null): void
    {
        if ($this->threshold <= 0) {
            return;
        }
        if ($error === null) {
            $this->store->forget($owner, $gateway);

            return;
        }
        if (! EgypayException::from($error)->isOutage()) {
            $this->store->forget($owner, $gateway);

            return;
        }
        $state = $this->store->get($owner, $gateway) ?? new CircuitState;
        $failures = $state->failures + 1;
        $openUntil = $state->openUntil;
        if ($failures >= $this->threshold) {
            $openUntil = ($this->clock)() + $this->cooldownMs;
        }
        $this->store->put($owner, $gateway, new CircuitState($failures, $openUntil));
    }

    /** Record a success. */
    public function recordSuccess(string $owner, string $gateway): void
    {
        $this->record($owner, $gateway);
    }

    /** Close every circuit (tests, an operator override). */
    public function reset(): void
    {
        $this->store->clear();
    }
}
