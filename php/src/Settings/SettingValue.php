<?php

declare(strict_types=1);

namespace Egypay\Settings;

/** One stored setting value (JSON) and, for a central value, whether tenants can't override it. */
final class SettingValue
{
    public function __construct(public readonly mixed $value, public readonly bool $locked = false) {}

    /** An unlocked value. */
    public static function new(mixed $value): self
    {
        return new self($value, false);
    }

    /** A locked value. */
    public static function locked(mixed $value): self
    {
        return new self($value, true);
    }
}
