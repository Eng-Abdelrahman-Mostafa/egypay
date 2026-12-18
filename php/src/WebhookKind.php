<?php

declare(strict_types=1);

namespace Egypay;

enum WebhookKind: string
{
    case Payment = 'payment';
    case Refund = 'refund';
    case Void = 'void';
    case Dispute = 'dispute';
}
