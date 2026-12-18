<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Stringable;

/** A presentment currency choice: `base` (no conversion), `local` (the customer's) or an ISO 4217 code. */
final class CurrencyChoice implements Stringable
{
    public const BASE = 'base';

    public const LOCAL = 'local';

    private function __construct(public readonly string $value) {}

    /** Parse `base`, `local` or a code (trimmed and upper-cased, not validated). */
    public static function parse(string $text): self
    {
        return match ($text) {
            self::BASE, self::LOCAL => new self($text),
            default => new self(strtoupper(trim($text))),
        };
    }

    /** Parse as a rule document does: a code must be three letters. */
    public static function decode(mixed $value, string $what): self
    {
        $text = Decoder::string($value, $what);
        $choice = self::parse($text);
        if ($choice->isCode() && preg_match('/^[A-Za-z]{3}$/', $choice->value) !== 1) {
            throw Decoder::fail("`{$text}` is not `base`, `local` or a currency code");
        }

        return $choice;
    }

    public static function base(): self
    {
        return new self(self::BASE);
    }

    public function isBase(): bool
    {
        return $this->value === self::BASE;
    }

    public function isLocal(): bool
    {
        return $this->value === self::LOCAL;
    }

    /** An explicit currency code (neither `base` nor `local`). */
    public function isCode(): bool
    {
        return ! $this->isBase() && ! $this->isLocal();
    }

    public function equals(self $other): bool
    {
        return $this->value === $other->value;
    }

    public function __toString(): string
    {
        return $this->value;
    }
}
