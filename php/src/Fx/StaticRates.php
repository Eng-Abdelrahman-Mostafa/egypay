<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;

/** Rates set in code or configuration. A pair is found directly or inverted exactly. */
final class StaticRates implements RateSource
{
    /** @param  list<Rate>  $rates */
    public function __construct(private array $rates = []) {}

    /** No rates. */
    public static function new(): self
    {
        return new self;
    }

    /** Add a rate (a later rate for the same pair wins). */
    public function with(Rate $rate): self
    {
        $copy = clone $this;
        $copy->rates[] = $rate;

        return $copy;
    }

    /**
     * Parse `EGYPAY_FX_RATES`-style text: `EGP:USD=1/48.25,EGP:SAR=1/13.10` (`from:to=rate/per`,
     * `/per` optional).
     *
     * @throws EgypayException `config` for a malformed entry, `fx` for an invalid rate
     */
    public static function parse(string $text): self
    {
        $rates = new self;
        foreach (explode(',', $text) as $entry) {
            $entry = trim($entry);
            if ($entry === '') {
                continue;
            }
            $malformed = fn () => EgypayException::config("malformed exchange rate `{$entry}`");
            if (! str_contains($entry, '=')) {
                throw $malformed();
            }
            [$pair, $value] = explode('=', $entry, 2);
            if (! str_contains($pair, ':')) {
                throw $malformed();
            }
            [$from, $to] = explode(':', $pair, 2);
            [$rate, $per] = str_contains($value, '/') ? explode('/', $value, 2) : [$value, '1'];
            $rates = $rates->with(Rate::new(Currency::of(trim($from)), Currency::of(trim($to)), trim($rate), trim($per)));
        }

        return $rates;
    }

    /** The rate for a pair, without I/O. */
    public function find(Currency $from, Currency $to): ?Rate
    {
        if ($from->equals($to)) {
            return Rate::identity($from);
        }
        foreach (array_reverse($this->rates) as $rate) {
            if ($rate->from->equals($from) && $rate->to->equals($to)) {
                return $rate;
            }
        }
        foreach (array_reverse($this->rates) as $rate) {
            if ($rate->from->equals($to) && $rate->to->equals($from)) {
                return $rate->inverse();
            }
        }

        return null;
    }

    /** @return list<Rate> every rate */
    public function rates(): array
    {
        return $this->rates;
    }

    public function rate(Currency $from, Currency $to, string $on): ?Rate
    {
        return $this->find($from, $to);
    }
}
