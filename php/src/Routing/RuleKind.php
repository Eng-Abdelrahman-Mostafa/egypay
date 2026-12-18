<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** `route` (the first match decides the gateways) or `constrain` (every match applies). */
enum RuleKind: string
{
    case Route = 'route';
    case Constrain = 'constrain';
}
