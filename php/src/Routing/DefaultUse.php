<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** What the default route is. */
enum DefaultUse: string
{
    /** The owner's settings route (the rule-less behaviour). */
    case SettingsRoute = 'settings_route';
    /** An explicit list. */
    case Gateways = 'gateways';
    /** No gateway: `no_gateway`. */
    case None = 'none';
}
