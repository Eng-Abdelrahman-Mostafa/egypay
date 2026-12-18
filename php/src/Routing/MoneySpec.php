<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** An amount in a rule: minor units as a decimal string, and the currency. */
final class MoneySpec
{
    public function __construct(public readonly string $minor, public readonly string $currency) {}

    public static function of(int $minor, string $currency): self
    {
        return new self((string) $minor, $currency);
    }

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['minor', 'currency']);

        return new self(
            Decoder::string(Decoder::required($fields, 'minor', $what), "{$what}.minor"),
            Decoder::string(Decoder::required($fields, 'currency', $what), "{$what}.currency"),
        );
    }

    /** The amount when well-formed (digits only). */
    public function minorUnits(): ?int
    {
        $text = trim($this->minor);
        if ($text === '' || ! ctype_digit($text)) {
            return null;
        }

        return Decoder::parseInt($text);
    }

    public function toValue(): stdClass
    {
        return (object) ['minor' => $this->minor, 'currency' => $this->currency];
    }
}
