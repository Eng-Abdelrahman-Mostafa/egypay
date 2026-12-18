<?php

declare(strict_types=1);

namespace Egypay\Circuit;

/** The consecutive outages of one (owner, gateway) and, while open, when the circuit half-opens. */
final class CircuitState
{
    /** @param  ?int  $openUntil  milliseconds of the breaker's clock; null while closed */
    public function __construct(public readonly int $failures = 0, public readonly ?int $openUntil = null) {}

    /** @return array{failures: int, open_until: ?int} */
    public function toArray(): array
    {
        return ['failures' => $this->failures, 'open_until' => $this->openUntil];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self((int) ($value['failures'] ?? 0), isset($value['open_until']) ? (int) $value['open_until'] : null);
    }
}
