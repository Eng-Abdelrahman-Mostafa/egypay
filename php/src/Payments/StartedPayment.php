<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Checkout\Checkout;
use Egypay\Store\PaymentTransaction;

/** A started checkout (or, for a repeated idempotency key, the first one: `replayed`). */
final class StartedPayment
{
    /** @param  list<array<string, mixed>>  $skipped  gateways routing skipped before this one */
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly Checkout $checkout,
        public readonly bool $replayed = false,
        public readonly mixed $intent = null,
        public readonly array $skipped = [],
    ) {}

    /** @return array<string, mixed> the JSON frontends read */
    public function toFrontend(): array
    {
        return $this->checkout->toFrontend();
    }
}
