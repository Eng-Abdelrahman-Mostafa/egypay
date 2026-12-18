<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment failed. Dispatched in the owner's scope after the change committed. */
final class PaymentFailed
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
