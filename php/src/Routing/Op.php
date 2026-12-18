<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The condition operators. */
enum Op: string
{
    case Eq = 'eq';
    case Ne = 'ne';
    case In = 'in';
    case NotIn = 'not_in';
    case Intersects = 'intersects';
    case Disjoint = 'disjoint';
    case ContainsAll = 'contains_all';
    case Between = 'between';
    case Exists = 'exists';
    case Missing = 'missing';
    case Any = 'any';
    case Time = 'time';
}
