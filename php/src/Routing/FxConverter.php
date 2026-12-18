<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Money;

/**
 * The currency conversion routing needs: `base` into `rate->to`, rounded once to a multiple of
 * `step`, with a markup in basis points applied before the rounding.
 */
interface FxConverter
{
    /**
     * @param  string  $rounding  `half_up`, `half_down`, `half_even`, `up`, `down`, `ceiling`, `floor`, `unnecessary`
     *
     * @throws FxConversionFailed with its code (`amount_too_small`, `invalid_rate`, …)
     */
    public function convert(Money $base, FxRate $rate, string $rounding, int $markupBps, int $step): Money;
}
