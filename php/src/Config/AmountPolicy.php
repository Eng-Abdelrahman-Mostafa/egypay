<?php

declare(strict_types=1);

namespace Egypay\Config;

/** How a settled amount must compare with the payment (R49): exactly, or at least. */
enum AmountPolicy: string
{
    case Exact = 'exact';
    case AtLeast = 'at_least';

    public static function tryParse(string $value): ?self
    {
        return match (strtolower(trim($value))) {
            'exact' => self::Exact,
            'at_least', 'at-least', 'covers' => self::AtLeast,
            default => null,
        };
    }
}
