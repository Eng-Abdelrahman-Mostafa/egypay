<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** What the picker shows for a route. */
enum Picker: string
{
    /** Exactly the listed gateways. */
    case Listed = 'listed';
    /** The listed gateways, then every other configured gateway in the base currency. */
    case ListedThenConfigured = 'listed_then_configured';
}
