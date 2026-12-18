<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Money;

/**
 * A normalised attribute value: a text, a boolean, a sorted set of strings, or an amount.
 *
 * @internal
 */
final class AttrValue
{
    /** @param  string|bool|list<string>|Money  $value */
    private function __construct(public readonly string|bool|array|Money $value) {}

    public static function text(string $text): self
    {
        return new self($text);
    }

    public static function bool(bool $flag): self
    {
        return new self($flag);
    }

    /**
     * A set: unique, sorted by bytes.
     *
     * @param  iterable<string>  $items
     */
    public static function set(iterable $items): self
    {
        return new self(self::sorted($items));
    }

    /**
     * Unique strings sorted by bytes.
     *
     * @param  iterable<string>  $items
     * @return list<string>
     */
    public static function sorted(iterable $items): array
    {
        $set = [];
        foreach ($items as $item) {
            $set[$item] = true;
        }
        $keys = array_map('strval', array_keys($set));
        sort($keys, SORT_STRING);

        return $keys;
    }

    public static function money(Money $money): self
    {
        return new self($money);
    }

    /** The value as the trace records it. */
    public function toJson(): mixed
    {
        return $this->value instanceof Money
            ? ['minor' => (string) $this->value->minor, 'currency' => $this->value->currency->code]
            : $this->value;
    }
}
