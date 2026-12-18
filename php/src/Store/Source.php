<?php

declare(strict_types=1);

namespace Egypay\Store;

/** Where a status change came from (`payment_transaction_events.source`). */
enum Source: string
{
    /** The checkout call. */
    case Checkout = 'checkout';
    /** A verified webhook whose signature covers the outcome. */
    case Webhook = 'webhook';
    /** An inquiry (after a webhook, a return, a sync or reconciliation). */
    case Inquiry = 'inquiry';
    /** A refund made through egypay. */
    case Refund = 'refund';
    /** A void made through egypay. */
    case Void = 'void';
    /** A capture made through egypay. */
    case Capture = 'capture';
    /** A cancellation made through egypay. */
    case Cancel = 'cancel';
    /** Application code, through `Payments::mark`. */
    case Manual = 'manual';
    /** The sync of a payment the central application collected on the tenant's behalf. */
    case Mirror = 'mirror';
}
