<?php

declare(strict_types=1);

namespace Egypay;

/** An operation a driver may support. */
enum Operation: string
{
    case Checkout = 'checkout';
    case Inquire = 'inquire';
    case Refund = 'refund';
    case Void = 'void';
    case Capture = 'capture';
    case Cancel = 'cancel';
    case Webhook = 'webhook';
    case Return = 'return';
    case ChargeSavedCard = 'charge_saved_card';
    case Payout = 'payout';
    case Complete = 'complete';
}
