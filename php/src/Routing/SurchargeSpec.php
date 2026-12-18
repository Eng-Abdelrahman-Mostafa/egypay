<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** A surcharge rule inside a constraint (amounts name their currency). */
final class SurchargeSpec
{
    public function __construct(
        public ?string $name = null,
        public ?string $bps = null,
        public ?MoneySpec $fixed = null,
        public ?MoneySpec $min = null,
        public ?MoneySpec $max = null,
        public ?string $gateway = null,
        public ?string $method = null,
        public ?string $currency = null,
    ) {}

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['name', 'bps', 'fixed', 'min', 'max', 'gateway', 'method', 'currency']);
        $money = fn (string $key) => isset($fields[$key]) ? MoneySpec::decode($fields[$key], "{$what}.{$key}") : null;

        return new self(
            Decoder::optionalString($fields, 'name', $what),
            Decoder::optionalString($fields, 'bps', $what),
            $money('fixed'),
            $money('min'),
            $money('max'),
            Decoder::optionalString($fields, 'gateway', $what),
            Decoder::optionalString($fields, 'method', $what),
            Decoder::optionalString($fields, 'currency', $what),
        );
    }

    public function toValue(): stdClass
    {
        $out = [];
        foreach (['name' => $this->name, 'bps' => $this->bps] as $key => $value) {
            if ($value !== null) {
                $out[$key] = $value;
            }
        }
        foreach (['fixed' => $this->fixed, 'min' => $this->min, 'max' => $this->max] as $key => $value) {
            if ($value !== null) {
                $out[$key] = $value->toValue();
            }
        }
        foreach (['gateway' => $this->gateway, 'method' => $this->method, 'currency' => $this->currency] as $key => $value) {
            if ($value !== null) {
                $out[$key] = $value;
            }
        }

        return (object) $out;
    }
}
