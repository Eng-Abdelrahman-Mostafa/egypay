<?php

declare(strict_types=1);

namespace Egypay\Config;

/** Where the payment tables live: the central connection, or the current (tenant) connection. */
enum Storage: string
{
    case Central = 'central';
    case Scoped = 'scoped';

    public static function tryParse(string $value): ?self
    {
        return match (strtolower(trim($value))) {
            'central' => self::Central,
            'scoped', 'tenant' => self::Scoped,
            default => null,
        };
    }
}
