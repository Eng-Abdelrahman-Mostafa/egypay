<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment (or its reference code) expired unpaid. Dispatched in the owner's scope after the change committed. */
final class PaymentExpired
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
