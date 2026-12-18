<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** An unpaid payment was cancelled. Dispatched in the owner's scope after the change committed. */
final class PaymentCancelled
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
