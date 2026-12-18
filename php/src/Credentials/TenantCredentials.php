<?php

declare(strict_types=1);

namespace Egypay\Credentials;

use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Config\Mode;
use Egypay\Drivers\Drivers;
use Egypay\Exceptions\EgypayException;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\TenancyBridge;

/**
 * Credentials from a tenant's own data (stancl/tenancy), under the `egypay` key; the central
 * config outside a tenant:
 *
 *     {"egypay": {"default": "paymob", "drivers": {"paymob": {"mode": "live", "secret_key": "…"}}}}
 *
 * A tenant without its own settings for a gateway has it unconfigured: it never silently uses the
 * central merchant account (a webhook signed with the central secret can't settle a tenant's
 * payment), unless fallback to central is enabled.
 */
final class TenantCredentials implements CredentialsResolver
{
    public const DATA_KEY = 'egypay';

    public function __construct(private readonly bool $fallback = false) {}

    /** Use the central config for gateways a tenant hasn't configured. */
    public function fallbackToCentral(bool $fallback = true): self
    {
        return new self($fallback);
    }

    public function resolve(Owner $owner, string $name, EgypayConfig $base): DriverConfig
    {
        $id = $owner->tenantId();
        if ($id === null) {
            return $base->driver($name);
        }
        $data = TenancyBridge::tenantData($id, self::DATA_KEY);
        $drivers = is_array($data) ? ($data['drivers'] ?? null) : null;
        $settings = is_array($drivers) ? ($drivers[$name] ?? null) : null;
        if (is_array($settings)) {
            $config = $this->fallback ? $base->driver($name) : new DriverConfig($name, $base->driver($name)->driver, $base->mode);

            return self::merge($config, $settings);
        }
        if ($this->fallback) {
            return $base->driver($name);
        }

        return new DriverConfig($name, $base->driver($name)->driver, $base->mode);
    }

    /**
     * Merge a tenant's settings for a gateway onto `$base`: secrets are the keys the driver
     * declares as secrets, everything else an option; `mode` and `driver` are recognised.
     *
     * @param  array<string, mixed>  $settings
     */
    public static function merge(DriverConfig $base, array $settings): DriverConfig
    {
        if (isset($settings['driver']) && is_string($settings['driver'])) {
            $base->driver = $settings['driver'];
        }
        $secrets = [];
        $class = Drivers::BUILT_IN[$base->driver] ?? null;
        if ($class !== null && class_exists($class)) {
            $gateway = new $class;
            $secrets = $gateway->configKeys()->secrets;
        }
        foreach ($settings as $key => $value) {
            $key = (string) $key;
            if ($value === null) {
                continue;
            }
            if (! is_scalar($value)) {
                throw EgypayException::config("tenant setting `{$key}` must be a scalar");
            }
            $text = is_bool($value) ? ($value ? 'true' : 'false') : (string) $value;
            if ($key === 'driver') {
                continue;
            }
            if ($key === 'mode') {
                $base->mode = Mode::parse($text);
            } elseif (in_array($key, $secrets, true)) {
                $base->credentials[$key] = $text;
            } else {
                $base->options[$key] = $text;
            }
        }

        return $base;
    }

    /** The current tenant's default gateway (`egypay.default` in its data), else the app's. */
    public static function defaultDriverName(EgypayConfig $base): string
    {
        $id = TenancyBridge::currentTenantId();
        if ($id !== null) {
            $data = TenancyBridge::tenantData($id, self::DATA_KEY);
            if (is_array($data) && is_string($data['default'] ?? null) && $data['default'] !== '') {
                return $data['default'];
            }
        }

        return $base->default;
    }
}
