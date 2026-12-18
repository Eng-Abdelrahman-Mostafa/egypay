<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Tenancy\Owner;
use Stancl\Tenancy\Tenancy;

/**
 * The settings providers of an application, in order, merged in layers: every provider's central
 * values (later providers win), then, inside a tenant scope, every provider's values for that
 * tenant except keys a central value marked locked (the platform enforces them).
 */
final class SettingsProviders
{
    /** @param  list<SettingsProvider>  $providers */
    public function __construct(private array $providers = []) {}

    /** No providers. */
    public static function new(): self
    {
        return new self;
    }

    /**
     * The providers an application gets when it registers none: {@see TenantDataSettings} (a
     * tenant's `data.<group>`) when stancl/tenancy is installed, nothing otherwise.
     */
    public static function defaults(): self
    {
        return class_exists(Tenancy::class) ? (new self)->with(new TenantDataSettings) : new self;
    }

    /** Add a provider after the ones already added (it wins over them). */
    public function with(SettingsProvider $provider): self
    {
        $copy = clone $this;
        $copy->providers[] = $provider;

        return $copy;
    }

    /** Whether there are none. */
    public function isEmpty(): bool
    {
        return $this->providers === [];
    }

    /** @return list<string> the providers' names, in order */
    public function names(): array
    {
        return array_map(fn (SettingsProvider $provider) => $provider->name(), $this->providers);
    }

    /**
     * The merged values of `group` for `owner`, as a JSON object: central values first, then
     * (for a tenant) the tenant's values except centrally locked keys. The first provider error
     * is thrown.
     *
     * @return array<string, mixed> by setting name
     */
    public function resolve(Owner $owner, string $group): array
    {
        $merged = [];
        $locked = [];
        foreach ($this->providers as $provider) {
            foreach ($provider->load(Owner::central(), $group) as $name => $value) {
                if ($value->locked) {
                    $locked[(string) $name] = true;
                }
                $merged[(string) $name] = $value->value;
            }
        }
        if (! $owner->isCentral()) {
            foreach ($this->providers as $provider) {
                foreach ($provider->load($owner, $group) as $name => $value) {
                    if (isset($locked[(string) $name])) {
                        continue;
                    }
                    $merged[(string) $name] = $value->value;
                }
            }
        }

        return $merged;
    }

    /**
     * Every provider's own stored value of one setting for `owner` (not merged, no central
     * fallback), in provider order: for settings layered by their content.
     *
     * @return list<SettingValue>
     */
    public function values(Owner $owner, string $group, string $name): array
    {
        $values = [];
        foreach ($this->providers as $provider) {
            $loaded = $provider->load($owner, $group);
            if (array_key_exists($name, $loaded)) {
                $values[] = $loaded[$name];
            }
        }

        return $values;
    }
}
