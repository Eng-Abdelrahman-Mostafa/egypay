<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Source;

/** A provider reported a different amount or currency than the stored one, or no amount: nothing settled; the report is in the history. */
final class AmountMismatch
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly Money $expected,
        public readonly ?Money $received,
        public readonly PaymentStatus $reportedStatus,
        public readonly Source $source,
    ) {}
}
