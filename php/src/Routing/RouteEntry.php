<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** One gateway of a route. */
final class RouteEntry
{
    /** @param  list<string>|null  $methods  method kinds offered through it (null: the gateway's own) */
    public function __construct(
        public string $gateway,
        public ?array $methods = null,
        public ?CurrencyChoice $currency = null,
        public ?string $currencyFallback = null,
        public ?string $label = null,
    ) {}

    /** `$gateway` with its defaults. */
    public static function new(string $gateway): self
    {
        return new self($gateway);
    }

    /** @param  iterable<string>  $methods  the only method kinds offered through it */
    public function methods(iterable $methods): self
    {
        $this->methods = [];
        foreach ($methods as $method) {
            $this->methods[] = (string) $method;
        }

        return $this;
    }

    /** Present in `$currency` (`base`, `local`, or an ISO code). */
    public function currency(string $currency): self
    {
        $this->currency = CurrencyChoice::parse($currency);

        return $this;
    }

    /** With `local`: the currency used when the gateway doesn't take the local one. */
    public function currencyFallback(string $currency): self
    {
        $this->currencyFallback = $currency;

        return $this;
    }

    /** The picker label. */
    public function label(string $label): self
    {
        $this->label = $label;

        return $this;
    }

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['gateway', 'methods', 'currency', 'currency_fallback', 'label']);

        return new self(
            Decoder::string(Decoder::required($fields, 'gateway', $what), "{$what}.gateway"),
            Decoder::optionalStrings($fields, 'methods', $what),
            isset($fields['currency']) ? CurrencyChoice::decode($fields['currency'], "{$what}.currency") : null,
            Decoder::optionalString($fields, 'currency_fallback', $what),
            Decoder::optionalString($fields, 'label', $what),
        );
    }

    public function toValue(): stdClass
    {
        $out = ['gateway' => $this->gateway];
        if ($this->methods !== null) {
            $out['methods'] = $this->methods;
        }
        if ($this->currency !== null) {
            $out['currency'] = $this->currency->value;
        }
        if ($this->currencyFallback !== null) {
            $out['currency_fallback'] = $this->currencyFallback;
        }
        if ($this->label !== null) {
            $out['label'] = $this->label;
        }

        return (object) $out;
    }
}
