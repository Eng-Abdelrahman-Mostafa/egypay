<?php

declare(strict_types=1);

namespace Egypay\Config;

use Egypay\Exceptions\EgypayException;

/** Sandbox or live, selecting the provider's base URLs (R4). */
enum Mode: string
{
    case Sandbox = 'sandbox';
    case Live = 'live';

    public static function tryParse(string $value): ?self
    {
        return match (strtolower(trim($value))) {
            'sandbox', 'test', 'staging' => self::Sandbox,
            'live', 'production', 'prod' => self::Live,
            default => null,
        };
    }

    public static function parse(string $value): self
    {
        return self::tryParse($value) ?? throw EgypayException::config('`'.strtolower(trim($value)).'` is not a mode (sandbox or live)');
    }

    public function isLive(): bool
    {
        return $this === self::Live;
    }
}
