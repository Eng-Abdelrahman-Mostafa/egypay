<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Config\Mode;
use Egypay\Exceptions\EgypayException;
use Egypay\Routing\Route;
use Egypay\Tenancy\Owner;

/**
 * egypay's own settings per owner (settings group `egypay`), layered over the config section by
 * the application's {@see SettingsProviders}: `default` (a gateway name), `route` (a list, or
 * comma-separated text), `mode` and `gateways` (per-gateway availability and display options).
 * Credentials are not settings of this group.
 */
final class EgypaySettings
{
    public const GROUP = 'egypay';

    /**
     * @param  list<string>  $route
     * @param  array<string, array<string, string>>  $gateways  options by gateway name
     */
    public function __construct(
        public Owner $owner,
        public string $default,
        public array $route,
        public Mode $mode,
        public array $gateways = [],
    ) {}

    /** The settings of `$owner`: the config, with the providers' merged values on top. */
    public static function resolve(Owner $owner, EgypayConfig $base, SettingsProviders $providers): self
    {
        return self::fromValues($owner, $base, $providers->resolve($owner, self::GROUP));
    }

    /**
     * As {@see resolve()}, with the application's config and settings providers (the defaults,
     * {@see SettingsProviders::defaults()}, when none are bound).
     */
    public static function current(?Owner $owner = null): self
    {
        $providers = app()->bound(SettingsProviders::class) ? app(SettingsProviders::class) : SettingsProviders::defaults();
        if (! $providers instanceof SettingsProviders) {
            throw EgypayException::config('the bound '.SettingsProviders::class.' is not a settings provider list');
        }

        return self::resolve($owner ?? Owner::current(), app(EgypayConfig::class), $providers);
    }

    /**
     * @param  array<string, mixed>  $merged  the merged values of the group
     *
     * @throws EgypayException `config` for a value of the wrong shape
     */
    public static function fromValues(Owner $owner, EgypayConfig $base, array $merged): self
    {
        $gateways = [];
        foreach ($base->drivers as $name => $driver) {
            $gateways[(string) $name] = $driver->options;
        }
        $settings = new self($owner, $base->default, $base->route, $base->mode, $gateways);
        if (is_string($merged['default'] ?? null)) {
            $settings->default = $merged['default'];
        }
        $route = $merged['route'] ?? null;
        if (is_array($route) && array_is_list($route)) {
            $settings->route = array_values(array_filter($route, 'is_string'));
        } elseif (is_string($route)) {
            $settings->route = EgypayConfig::list($route);
        } elseif ($route !== null) {
            throw EgypayException::config('setting `egypay.route` must be a list');
        }
        if (is_string($merged['mode'] ?? null)) {
            $settings->mode = Mode::parse($merged['mode']);
        }
        $options = $merged['gateways'] ?? null;
        if ($options !== null) {
            if (! is_array($options) || ($options !== [] && array_is_list($options))) {
                throw EgypayException::config('setting `egypay.gateways` must be an object');
            }
            foreach ($options as $name => $values) {
                if (! is_array($values) || ($values !== [] && array_is_list($values))) {
                    throw EgypayException::config("setting `egypay.gateways.{$name}` must be an object");
                }
                foreach ($values as $key => $value) {
                    $text = self::scalar($value);
                    if ($text !== null) {
                        $settings->gateways[(string) $name][(string) $key] = $text;
                    }
                }
            }
        }

        return $settings;
    }

    /** The route: the `route` setting, else the default gateway alone. */
    public function route(): Route
    {
        return $this->route === [] ? Route::primary($this->default) : new Route($this->route);
    }

    /** Apply this owner's availability and display options to a gateway config. */
    public function apply(DriverConfig $config): DriverConfig
    {
        foreach ($this->gateways[$config->name] ?? [] as $key => $value) {
            if (in_array($key, DriverConfig::COMMON_OPTIONS, true)) {
                $config->options[$key] = $value;
            }
        }

        return $config;
    }

    /** A setting value as option text (lists joined with commas); null for objects and null. */
    private static function scalar(mixed $value): ?string
    {
        return match (true) {
            is_string($value) => $value,
            is_bool($value) => $value ? 'true' : 'false',
            is_int($value), is_float($value) => (string) $value,
            is_array($value) && array_is_list($value) => implode(',', array_filter(array_map(self::scalar(...), $value), fn (?string $text) => $text !== null)),
            default => null,
        };
    }
}
