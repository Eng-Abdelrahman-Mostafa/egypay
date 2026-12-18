<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\PaymentStatus;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Source;

/** Any status change, dispatched alongside the specific event. */
final class PaymentStatusChanged
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly PaymentStatus $from,
        public readonly PaymentStatus $to,
        public readonly Source $source,
    ) {}
}
