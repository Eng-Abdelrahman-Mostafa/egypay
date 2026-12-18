<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Which signal decided `customer.country`. */
enum CountrySource: string
{
    case Explicit = 'explicit';
    case Billing = 'billing';
    case Phone = 'phone';
    case Ip = 'ip';
}
