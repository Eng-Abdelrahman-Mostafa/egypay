<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** What a route does when every listed gateway is unavailable. */
enum Fallback: string
{
    /** Fail with `no_gateway`. */
    case None = 'none';
    /** Continue with the default route. */
    case Default = 'default';
}
