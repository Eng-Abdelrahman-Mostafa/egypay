<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Money\Currency;

/** The registered rate source (none by default: only `currency: "base"` routes work then). */
final class Rates
{
    public function __construct(private ?RateSource $source = null) {}

    /** Whether a source is registered. */
    public function isAvailable(): bool
    {
        return $this->source !== null;
    }

    /** The rate for a pair (the identity, even without a source, when the currencies are equal). */
    public function rate(Currency $from, Currency $to, string $on): ?Rate
    {
        if ($from->equals($to)) {
            return Rate::identity($from);
        }

        return $this->source?->rate($from, $to, $on);
    }
}
