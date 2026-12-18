<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;

/** How the one rounding of a conversion rounds. */
enum Rounding: string
{
    /** Nearest; ties away from zero (the default; PHP's `round()`). */
    case HalfUp = 'half_up';
    /** Nearest; ties toward zero. */
    case HalfDown = 'half_down';
    /** Nearest; ties to the even neighbour (banker's rounding). */
    case HalfEven = 'half_even';
    /** Away from zero. */
    case Up = 'up';
    /** Toward zero. */
    case Down = 'down';
    /** Toward positive infinity. */
    case Ceiling = 'ceiling';
    /** Toward negative infinity. */
    case Floor = 'floor';
    /** No rounding allowed: an inexact result is an error (`rounding_necessary`). */
    case Unnecessary = 'unnecessary';

    /** The wire name (`half_up`, …). */
    public function asStr(): string
    {
        return $this->value;
    }

    /** Parse a wire name; anything else is a `config` error. */
    public static function parse(string $text): self
    {
        return self::tryFrom(trim($text)) ?? throw EgypayException::config('unknown rounding mode `'.trim($text).'`');
    }
}
