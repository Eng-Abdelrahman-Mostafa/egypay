<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The gateways a routed checkout tries, primary first (duplicates and blanks dropped). */
final class Route
{
    /** @var list<string> */
    private array $gateways = [];

    /** @param  iterable<string>  $gateways */
    public function __construct(iterable $gateways = [])
    {
        foreach ($gateways as $gateway) {
            $this->add($gateway);
        }
    }

    /** A route starting with `$gateway`. */
    public static function primary(string $gateway): self
    {
        return new self([$gateway]);
    }

    /** Add a fallback (ignored when already on the route). */
    public function then(string $gateway): self
    {
        $copy = clone $this;
        $copy->add($gateway);

        return $copy;
    }

    /** @return list<string> the gateways, primary first */
    public function gateways(): array
    {
        return $this->gateways;
    }

    public function isEmpty(): bool
    {
        return $this->gateways === [];
    }

    private function add(string $gateway): void
    {
        if ($gateway !== '' && ! in_array($gateway, $this->gateways, true)) {
            $this->gateways[] = $gateway;
        }
    }
}
