<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Whose rules a layer holds. */
enum LayerOwner: string
{
    case Central = 'central';
    case Tenant = 'tenant';
}
