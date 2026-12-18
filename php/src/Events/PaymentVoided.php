<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment was voided. Dispatched in the owner's scope after the change committed. */
final class PaymentVoided
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
