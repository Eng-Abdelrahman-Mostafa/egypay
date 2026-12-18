<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Store\PaymentTransaction;

/** A payment was authorised (and needs a capture). Dispatched in the owner's scope after the change committed. */
final class PaymentAuthorized
{
    public function __construct(public readonly PaymentTransaction $payment) {}
}
