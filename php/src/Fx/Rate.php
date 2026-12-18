<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;

/** An exchange rate: `rate / per` units of `to` per unit of `from`, as exact decimal strings. */
final class Rate
{
    /**
     * A rate as stored (not validated: use {@see Rate::new()} for one built from input).
     *
     * @param  string  $rate  units of `to`…
     * @param  string  $per  …per this many units of `from`
     * @param  ?string  $on  the day the rate applies to (`YYYY-MM-DD`), when the source says
     * @param  string  $provider  where it came from (`static`, a provider name)
     */
    public function __construct(
        public Currency $from,
        public Currency $to,
        public string $rate,
        public string $per,
        public ?string $on = null,
        public string $provider = 'static',
    ) {}

    /**
     * `rate` units of `to` per `per` units of `from`.
     *
     * @throws EgypayException `fx` (`invalid_rate`) when either isn't a positive decimal
     */
    public static function new(Currency|string $from, Currency|string $to, string $rate, string $per = '1'): self
    {
        $value = new self(
            $from instanceof Currency ? $from : Currency::of($from),
            $to instanceof Currency ? $to : Currency::of($to),
            $rate,
            $per,
        );
        $value->ratio();

        return $value;
    }

    /** The identity rate of a currency. */
    public static function identity(Currency $currency): self
    {
        return new self($currency, $currency, '1', '1', null, 'identity');
    }

    /** The same rate, the other way round (exact: `rate` and `per` swap). */
    public function inverse(): self
    {
        return new self($this->to, $this->from, $this->per, $this->rate, $this->on, $this->provider);
    }

    /** Set the provider name. */
    public function provider(string $provider): self
    {
        $copy = clone $this;
        $copy->provider = $provider;

        return $copy;
    }

    /** Set the day the rate applies to. */
    public function on(string $day): self
    {
        $copy = clone $this;
        $copy->on = $day;

        return $copy;
    }

    /**
     * `[numerator, denominator]` of `rate / per`, reduced, as exact integer strings.
     *
     * @return array{0: string, 1: string}
     *
     * @throws EgypayException `fx` (`invalid_rate`, `overflow`)
     */
    public function ratio(): array
    {
        $rate = self::decimal($this->rate);
        $per = self::decimal($this->per);
        if ($rate === null || $per === null) {
            throw FxError::InvalidRate->exception();
        }
        if (BigInt::cmp($rate[0], '0') <= 0 || BigInt::cmp($per[0], '0') <= 0) {
            throw FxError::InvalidRate->exception();
        }
        // rate.m / 10^rs ÷ (per.m / 10^ps) = rate.m × 10^ps / (per.m × 10^rs)
        $numerator = Exact::mul($rate[0], Exact::pow10($per[1]));
        $denominator = Exact::mul($per[0], Exact::pow10($rate[1]));

        return Exact::reduce($numerator, $denominator);
    }

    /**
     * An exact decimal `[mantissa, scale]` (`mantissa × 10^-scale`), null when it isn't one or
     * doesn't fit in 128 bits.
     *
     * @return array{0: string, 1: int}|null
     */
    private static function decimal(string $text): ?array
    {
        $text = trim($text);
        $negative = str_starts_with($text, '-');
        $digits = $negative ? substr($text, 1) : $text;
        [$whole, $fraction] = str_contains($digits, '.') ? explode('.', $digits, 2) : [$digits, ''];
        if ($whole === '' && $fraction === '') {
            return null;
        }
        foreach ([$whole, $fraction] as $part) {
            if ($part !== '' && ! ctype_digit($part)) {
                return null;
            }
        }
        $mantissa = BigInt::of(($whole.$fraction) === '' ? '0' : $whole.$fraction);
        if (! BigInt::fitsI128($mantissa)) {
            return null;
        }

        return [$negative ? BigInt::neg($mantissa) : $mantissa, strlen($fraction)];
    }

    /** @param  array<string, mixed>  $value  the serde shape */
    public static function fromArray(array $value): self
    {
        return new self(
            Currency::of((string) $value['from']),
            Currency::of((string) $value['to']),
            (string) $value['rate'],
            (string) ($value['per'] ?? '1'),
            isset($value['on']) ? (string) $value['on'] : null,
            (string) ($value['provider'] ?? ''),
        );
    }

    /** @return array<string, string> */
    public function toArray(): array
    {
        $out = ['from' => $this->from->code, 'to' => $this->to->code, 'rate' => $this->rate, 'per' => $this->per];
        if ($this->on !== null) {
            $out['on'] = $this->on;
        }
        $out['provider'] = $this->provider;

        return $out;
    }

    public function equals(self $other): bool
    {
        return $this->toArray() === $other->toArray();
    }
}
