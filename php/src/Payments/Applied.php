<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Store\PaymentTransaction;

/** What applying an update did. */
final class Applied
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly bool $changed,
        public readonly bool $mismatch,
    ) {}
}
