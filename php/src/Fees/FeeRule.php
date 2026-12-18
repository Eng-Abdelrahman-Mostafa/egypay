<?php

declare(strict_types=1);

namespace Egypay\Fees;

use Egypay\Fx\BigInt;
use Egypay\Money\Currency;
use Egypay\Money\Money;

/**
 * A fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor units,
 * clamped to a minimum and maximum, applying to the transactions its filters match.
 */
final class FeeRule
{
    /**
     * @param  int  $bps  percentage in basis points (`275` = 2.75%)
     * @param  int  $fixedMinor  fixed part in minor units of the transaction's currency
     * @param  ?int  $minMinor  minimum fee in minor units
     * @param  ?int  $maxMinor  maximum fee in minor units
     * @param  ?string  $provider  only this provider (driver config name)
     * @param  ?string  $currency  only this currency (ISO code)
     * @param  ?string  $method  only this method kind (`card`, `wallet`, `kiosk`, …)
     * @param  ?string  $name  a name for reports (`card processing`, `platform commission`)
     */
    public function __construct(
        public int $bps = 0,
        public int $fixedMinor = 0,
        public ?int $minMinor = null,
        public ?int $maxMinor = null,
        public ?string $provider = null,
        public ?string $currency = null,
        public ?string $method = null,
        public ?string $name = null,
    ) {}

    /** A percentage fee in basis points. */
    public static function percentBps(int $bps): self
    {
        return new self(bps: $bps);
    }

    /** A fixed fee in minor units. */
    public static function fixed(int $minor): self
    {
        return new self(fixedMinor: $minor);
    }

    /** Add a fixed part. */
    public function plusFixed(int $minor): self
    {
        $copy = clone $this;
        $copy->fixedMinor = $minor;

        return $copy;
    }

    /** Clamp to at least `minor`. */
    public function min(int $minor): self
    {
        $copy = clone $this;
        $copy->minMinor = $minor;

        return $copy;
    }

    /** Clamp to at most `minor`. */
    public function max(int $minor): self
    {
        $copy = clone $this;
        $copy->maxMinor = $minor;

        return $copy;
    }

    /** Only for `provider`. */
    public function provider(string $provider): self
    {
        $copy = clone $this;
        $copy->provider = $provider;

        return $copy;
    }

    /** Only for `currency`. */
    public function currency(string $currency): self
    {
        $copy = clone $this;
        $copy->currency = strtoupper($currency);

        return $copy;
    }

    /** Only for a method kind. */
    public function method(string $method): self
    {
        $copy = clone $this;
        $copy->method = $method;

        return $copy;
    }

    /** Name the rule. */
    public function named(string $name): self
    {
        $copy = clone $this;
        $copy->name = $name;

        return $copy;
    }

    /** Whether the rule applies. */
    public function matches(string $provider, Currency $currency, ?string $method): bool
    {
        return ($this->provider === null || $this->provider === $provider)
            && ($this->currency === null || strcasecmp($this->currency, $currency->code) === 0)
            && ($this->method === null || $method === $this->method);
    }

    /** How specific the rule is (more filters win). */
    public function specificity(): int
    {
        return (int) ($this->provider !== null) + (int) ($this->currency !== null) + (int) ($this->method !== null);
    }

    /** The fee on `amount`, rounded half up to the minor unit, never more than the amount. */
    public function fee(Money $amount): Money
    {
        $gross = (string) max($amount->minor, 0);
        $fee = BigInt::min(BigInt::max($this->uncapped($gross), '0'), $gross);

        return new Money(BigInt::toInt($fee), $amount->currency);
    }

    /**
     * `round_half_up(gross × bps / 10000) + fixed`, then the minimum and maximum (not clamped to
     * the gross: a surcharge is added to the amount).
     *
     * @internal
     */
    public function uncapped(string $gross): string
    {
        [$percent] = BigInt::divEuclid(BigInt::add(BigInt::mul($gross, (string) $this->bps), '5000'), '10000');
        $fee = BigInt::add($percent, (string) $this->fixedMinor);
        if ($this->minMinor !== null) {
            $fee = BigInt::max($fee, (string) $this->minMinor);
        }
        if ($this->maxMinor !== null) {
            $fee = BigInt::min($fee, (string) $this->maxMinor);
        }

        return $fee;
    }

    /** @param  array<string, mixed>  $value  the serde shape */
    public static function fromArray(array $value): self
    {
        $int = fn (string $key) => isset($value[$key]) ? (int) $value[$key] : null;
        $string = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            (int) ($value['bps'] ?? 0),
            (int) ($value['fixed_minor'] ?? 0),
            $int('min_minor'),
            $int('max_minor'),
            $string('provider'),
            $string('currency'),
            $string('method'),
            $string('name'),
        );
    }

    /** @return array<string, int|string|null> */
    public function toArray(): array
    {
        return [
            'bps' => $this->bps,
            'fixed_minor' => $this->fixedMinor,
            'min_minor' => $this->minMinor,
            'max_minor' => $this->maxMinor,
            'provider' => $this->provider,
            'currency' => $this->currency,
            'method' => $this->method,
            'name' => $this->name,
        ];
    }
}
