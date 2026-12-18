<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Gateway\Dispute;
use Egypay\Money\Money;
use Egypay\Store\PaymentTransaction;

/** The provider reported a dispute, chargeback or reversal: the payment is flagged for review, its status unchanged. */
final class PaymentDisputed
{
    public function __construct(
        public readonly PaymentTransaction $payment,
        public readonly Dispute $dispute,
        public readonly ?Money $amount = null,
    ) {}
}
