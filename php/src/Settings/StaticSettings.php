<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Tenancy\Owner;

/** Setting values set in code. */
final class StaticSettings implements SettingsProvider
{
    /** @var array<string, array<string, array<string, SettingValue>>> owner key → group → name → value */
    private array $values = [];

    /** No values. */
    public static function new(): self
    {
        return new self;
    }

    /** Set `group.name` for `owner`. */
    public function set(Owner $owner, string $group, string $name, mixed $value): self
    {
        return $this->insert($owner, $group, $name, SettingValue::new($value));
    }

    /** Set `group.name` for `owner`, locked (meaningful for central values). */
    public function lock(Owner $owner, string $group, string $name, mixed $value): self
    {
        return $this->insert($owner, $group, $name, SettingValue::locked($value));
    }

    /** Store a value as given. */
    public function insert(Owner $owner, string $group, string $name, SettingValue $value): self
    {
        $copy = clone $this;
        $copy->values[$owner->key][$group][$name] = $value;

        return $copy;
    }

    public function load(Owner $owner, string $group): array
    {
        $values = $this->values[$owner->key][$group] ?? [];
        ksort($values, SORT_STRING);

        return $values;
    }

    public function name(): string
    {
        return 'static';
    }
}
