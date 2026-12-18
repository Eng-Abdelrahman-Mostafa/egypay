<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Currency;

/** An exchange rate as routing facts carry it: `rate / per` units of `to` per unit of `from`. */
final class FxRate
{
    public function __construct(
        public readonly Currency $from,
        public readonly Currency $to,
        public readonly string $rate,
        public readonly string $per,
        public readonly ?string $on = null,
        public readonly string $provider = '',
    ) {}

    /** The identity rate of a currency. */
    public static function identity(Currency $currency): self
    {
        return new self($currency, $currency, '1', '1', null, 'identity');
    }

    /** The same rate the other way round (`rate` and `per` swap). */
    public function inverse(): self
    {
        return new self($this->to, $this->from, $this->per, $this->rate, $this->on, $this->provider);
    }

    /** @param  array<string, mixed>  $value  `{"from", "to", "rate", "per", "on"?, "provider"?}` */
    public static function fromArray(array $value): self
    {
        foreach (['from', 'to', 'rate', 'per'] as $key) {
            if (! is_string($value[$key] ?? null)) {
                throw Decoder::fail("a rate needs a string `{$key}`");
            }
        }

        return new self(
            Currency::of($value['from']),
            Currency::of($value['to']),
            $value['rate'],
            $value['per'],
            is_string($value['on'] ?? null) ? $value['on'] : null,
            is_string($value['provider'] ?? null) ? $value['provider'] : '',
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
}
