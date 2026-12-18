<?php

declare(strict_types=1);

namespace Egypay;

/** A step the merchant must take after the payer approved (PayPal: capture the order). */
enum Completion: string
{
    case Capture = 'capture';
}
