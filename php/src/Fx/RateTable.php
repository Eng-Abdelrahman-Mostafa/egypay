<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Money\Currency;

/** A table of rates by `(from, to)`, as used by an evaluation. */
final class RateTable
{
    /** @var array<string, Rate> by `FROM:TO` */
    private array $rates = [];

    /** @param  iterable<Rate>  $rates */
    public static function fromRates(iterable $rates): self
    {
        $table = new self;
        foreach ($rates as $rate) {
            $table->insert($rate);
        }

        return $table;
    }

    /** Add a rate (replacing the pair's previous one). */
    public function insert(Rate $rate): void
    {
        $this->rates[$rate->from->code.':'.$rate->to->code] = $rate;
    }

    /** The rate for a pair: direct, inverted, or the identity. */
    public function find(Currency $from, Currency $to): ?Rate
    {
        if ($from->equals($to)) {
            return Rate::identity($from);
        }
        $direct = $this->rates[$from->code.':'.$to->code] ?? null;
        if ($direct !== null) {
            return $direct;
        }
        $inverse = $this->rates[$to->code.':'.$from->code] ?? null;

        return $inverse?->inverse();
    }

    /** Whether there are no rates. */
    public function isEmpty(): bool
    {
        return $this->rates === [];
    }

    /** @return list<Rate> the rates, ordered by pair */
    public function all(): array
    {
        $rates = $this->rates;
        ksort($rates);

        return array_values($rates);
    }
}
