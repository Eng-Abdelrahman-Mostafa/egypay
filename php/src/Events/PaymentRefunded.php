<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Money\Money;
use Egypay\Store\PaymentRefund;
use Egypay\Store\PaymentTransaction;

/** Money was returned for a payment (`payment->refunded` is the running total; `amount` what this refund returned, when known). */
final class PaymentRefunded
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly ?Money $amount = null,
        public readonly ?PaymentRefund $refund = null,
    ) {}
}
