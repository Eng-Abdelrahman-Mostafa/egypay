<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\PaymentMethod;

/** A customer's choice from the picker: a gateway, optionally a method and driver options. */
final class Selection
{
    /** @param  array<string, mixed>  $options  driver options for this attempt, added to the intent's */
    public function __construct(
        public string $gateway,
        public ?PaymentMethod $method = null,
        public array $options = [],
    ) {}

    /** Pay through `$gateway` with its default method set. */
    public static function of(string $gateway): self
    {
        return new self($gateway);
    }

    /** Pay with `$method`. */
    public function method(PaymentMethod $method): self
    {
        $copy = clone $this;
        $copy->method = $method;

        return $copy;
    }

    /** Add a driver option (`wallet_phone`, …). */
    public function option(string $key, mixed $value): self
    {
        $copy = clone $this;
        $copy->options[$key] = $value;

        return $copy;
    }

    /** The chosen method kind, `default` for the gateway's own page. */
    public function methodKind(): string
    {
        return $this->method?->kind() ?? 'default';
    }
}
