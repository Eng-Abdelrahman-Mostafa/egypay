<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Money\Currency;

/**
 * Where exchange rates come from. `$on` is the UTC day the quote is made (`YYYY-MM-DD`); a
 * source returns its latest rate on or before it, or null when it has no rate for the pair.
 */
interface RateSource
{
    public function rate(Currency $from, Currency $to, string $on): ?Rate;
}
