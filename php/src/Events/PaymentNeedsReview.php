<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment needs a person: paid after it failed, expired or was cancelled, or paid twice. */
final class PaymentNeedsReview
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly string $reason,
    ) {}
}
