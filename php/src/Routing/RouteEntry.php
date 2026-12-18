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
