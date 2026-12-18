<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment became `paid`. Dispatched in the owner's scope after the change committed. */
final class PaymentSucceeded
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
