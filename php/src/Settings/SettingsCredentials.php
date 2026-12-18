<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Crypt\PhpSerializer;
use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;

/**
 * Driver credentials from a settings table (spatie/laravel-settings), central and per tenant.
 *
 * Each merchant account is a settings group: one row per property (`group`, `name`, `locked`,
 * `payload`), some payloads encrypted with `Crypt`. Rows are read through any
 * {@see SettingsProvider} and each property is mapped to a driver key with a {@see CredentialMap}.
 *
 * Every owner is read on its own: a tenant gets only the rows stored for it, never the central
 * account's secrets, unless {@see inheritCentral()} says so (a platform whose tenants all sell
 * through its account).
 */
final class SettingsCredentials
{
    /** @var array<string, CredentialMap> */
    private array $maps = [];

    private ?LaravelCrypt $crypt = null;

    private bool $inheritCentral = false;

    private bool $unmappedFromConfig = true;

    /** Credentials read through `provider`. */
    public function __construct(private readonly SettingsProvider $provider) {}

    public static function new(SettingsProvider $provider): self
    {
        return new self($provider);
    }

    /** Read driver config `name` with `map`. */
    public function map(string $name, CredentialMap $map): self
    {
        $copy = clone $this;
        $copy->maps[$name] = $map;

        return $copy;
    }

    /** Decrypt with this key instead of the application key (values written by another application). */
    public function crypt(LaravelCrypt $crypt): self
    {
        $copy = clone $this;
        $copy->crypt = $crypt;

        return $copy;
    }

    /**
     * Use the central rows for a tenant that has none for a driver (tenants selling through the
     * platform's account). Off by default.
     */
    public function inheritCentral(bool $inherit = true): self
    {
        $copy = clone $this;
        $copy->inheritCentral = $inherit;

        return $copy;
    }

    /** Whether drivers without a map fall back to the config section (default true). */
    public function unmappedFromConfig(bool $fallback): self
    {
        $copy = clone $this;
        $copy->unmappedFromConfig = $fallback;

        return $copy;
    }

    /** Whether driver config `name` has a map. */
    public function maps(string $name): bool
    {
        return isset($this->maps[$name]);
    }

    /** The provider the rows come from. */
    public function provider(): SettingsProvider
    {
        return $this->provider;
    }

    /** Whether `value` looks like a Laravel `Crypt` envelope (base64 JSON with `iv`, `value`, `mac`). */
    public static function looksEncrypted(string $value): bool
    {
        return LaravelCrypt::looksEncrypted($value);
    }

    /**
     * The config for `name` of `owner`, read from its settings group. `$defaults` is the config
     * section of `name` (its mode, driver, availability and display options); without one the
     * driver is `name` in sandbox mode.
     *
     * @throws EgypayException provider errors; `config` for a value that doesn't decrypt or an
     *                         unknown mode; `not_configured` for an unmapped driver when the
     *                         config section is not a fallback
     */
    public function read(Owner $owner, string $name, ?DriverConfig $defaults = null): DriverConfig
    {
        $defaults ??= new DriverConfig($name);
        $map = $this->maps[$name] ?? null;
        if ($map === null) {
            if ($this->unmappedFromConfig) {
                return $defaults;
            }

            throw EgypayException::notConfigured($name, 'a settings map');
        }
        $rows = $this->rows($owner, $map);
        $config = new DriverConfig($name, $map->driverName() ?? $defaults->driver, $defaults->mode);
        // Availability and display options from the config section stay; credentials don't leak
        // from the environment into a settings-backed owner.
        foreach ($defaults->options as $key => $value) {
            if (in_array($key, DriverConfig::COMMON_OPTIONS, true)) {
                $config->options[$key] = $value;
            }
        }
        foreach ($map->fields() as $field) {
            $row = $rows[$field['property']] ?? null;
            $value = $row === null ? null : self::text($row->value);
            if ($value === null || $value === '') {
                continue;
            }
            $value = match ($field['kind']) {
                CredentialKind::Option, CredentialKind::Secret => $value,
                CredentialKind::Encrypted => $this->decrypt($map->group(), $field['property'], $value),
                CredentialKind::MaybeEncrypted => LaravelCrypt::looksEncrypted($value)
                    ? $this->decrypt($map->group(), $field['property'], $value)
                    : $value,
            };
            if ($field['kind'] === CredentialKind::Option) {
                $config->options[$field['key']] = $value;
            } else {
                $config->credentials[$field['key']] = $value;
            }
        }
        $modeProperty = $map->modeProperty();
        if ($modeProperty !== null && isset($rows[$modeProperty]) && ($mode = self::text($rows[$modeProperty]->value)) !== null) {
            $config->mode = self::parseMode($mode, $map->group());
        }
        $enabledProperty = $map->enabledProperty();
        if ($enabledProperty !== null && isset($rows[$enabledProperty])) {
            $config->options['enabled'] = self::truthy($rows[$enabledProperty]->value) ? 'true' : 'false';
        }

        return $config;
    }

    /** The config for `name` of `owner` (as {@see read()}). */
    public function resolve(Owner $owner, string $name, ?DriverConfig $defaults = null): DriverConfig
    {
        return $this->read($owner, $name, $defaults);
    }

    /** @return array<string, SettingValue> */
    private function rows(Owner $owner, CredentialMap $map): array
    {
        $rows = $this->provider->load($owner, $map->group());
        if ($rows === [] && $this->inheritCentral && ! $owner->isCentral()) {
            return $this->provider->load(Owner::central(), $map->group());
        }

        return $rows;
    }

    private function decrypt(string $group, string $property, string $payload): string
    {
        $crypt = $this->crypt ?? LaravelCrypt::fromApp();
        try {
            $plain = $crypt->decryptString($payload);
        } catch (EgypayException $error) {
            throw EgypayException::config("settings `{$group}.{$property}`: {$error->getMessage()}");
        }
        // `Crypt::encrypt` serializes the value first; `Crypt::encryptString` doesn't.
        try {
            $value = PhpSerializer::unserialize($plain);
        } catch (EgypayException) {
            return $plain;
        }

        return self::text($value) ?? throw EgypayException::config("settings `{$group}.{$property}` decrypted to null");
    }

    /** A stored value as text: null stays null, scalars as JSON spells them, the rest as JSON. */
    private static function text(mixed $value): ?string
    {
        return match (true) {
            $value === null => null,
            is_string($value) => $value,
            is_bool($value) => $value ? 'true' : 'false',
            default => Json::encode($value),
        };
    }

    private static function parseMode(string $value, string $group): Mode
    {
        $mode = strtolower(trim($value));

        return match ($mode) {
            'live', 'production', 'prod' => Mode::Live,
            'test', 'sandbox', 'staging', 'testing' => Mode::Sandbox,
            default => throw EgypayException::config("settings group `{$group}`: unknown mode `{$mode}`"),
        };
    }

    private static function truthy(mixed $value): bool
    {
        return match (true) {
            is_bool($value) => $value,
            is_int($value) => $value !== 0,
            is_string($value) => ! in_array(strtolower(trim($value)), ['', '0', 'false', 'no', 'off'], true),
            default => false,
        };
    }
}
