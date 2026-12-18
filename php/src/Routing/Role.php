<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** How a candidate is used: tried by a routed checkout, or offered by the picker only. */
enum Role: string
{
    case Route = 'route';
    case PickerOnly = 'picker_only';
}
