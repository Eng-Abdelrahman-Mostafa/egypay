<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Config\DriverConfig;
use Egypay\Gateway\Capabilities;
use stdClass;

/** What evaluation knows about one gateway of the owner. */
final class GatewayFact
{
    /**
     * @param  bool  $configured  the owner has every required credential
     * @param  list<string>  $methods  the method kinds it offers (empty: unknown)
     * @param  list<string>|null  $currencies  the presentment currencies it takes (null: any)
     * @param  array<string, list<string>>  $methodCurrencies  methods available only in some currencies
     * @param  array<string, Limit>  $limits  per-currency limits
     * @param  array<string, string>  $granularity  per-currency step
     */
    public function __construct(
        public string $driver = '',
        public bool $configured = false,
        public bool $enabled = true,
        public bool $circuitOpen = false,
        public array $methods = [],
        public ?array $currencies = null,
        public array $methodCurrencies = [],
        public array $limits = [],
        public array $granularity = [],
        public ?string $defaultCurrency = null,
        public ?string $label = null,
    ) {
        ksort($this->methodCurrencies, SORT_STRING);
        ksort($this->limits, SORT_STRING);
        ksort($this->granularity, SORT_STRING);
    }

    /**
     * The fact of a driver: its capabilities narrowed by the config's `methods` and `currencies`
     * options, `min_minor`/`max_minor` in `limits_currency` (else its single configured currency,
     * else EGP), and the provider's own minimums and steps.
     */
    public static function fromDriver(DriverConfig $config, Capabilities $capabilities, bool $configured, bool $circuitOpen = false): self
    {
        $allowed = $config->methods();
        $configuredCurrencies = $config->currencies();
        $taken = $capabilities->currencies->currencies;
        $currencies = match (true) {
            $taken === null => $configuredCurrencies === [] ? null : $configuredCurrencies,
            $configuredCurrencies === [] => array_values($taken),
            default => array_values(array_filter($taken, fn (string $c) => in_array($c, $configuredCurrencies, true))),
        };
        $limits = [];
        foreach ($capabilities->currencies->minimums as $currency => $min) {
            $limits[(string) $currency] = Limit::of($min, null);
        }
        if ($config->minMinor() !== null || $config->maxMinor() !== null) {
            $currency = $config->get('limits_currency');
            $currency = $currency !== null ? strtoupper($currency) : (count($configuredCurrencies) === 1 ? $configuredCurrencies[0] : 'EGP');
            $limit = Limit::of($config->minMinor(), $config->maxMinor());
            $limits[$currency] = isset($limits[$currency]) ? $limits[$currency]->stricter($limit) : $limit;
        }
        $granularity = [];
        foreach ($capabilities->currencies->granularity as $currency => $step) {
            $granularity[(string) $currency] = (string) $step;
        }
        $default = $config->get('currency');

        return new self(
            $config->driver,
            $configured,
            $config->isEnabled(),
            $circuitOpen,
            array_values(array_filter($capabilities->methods, fn (string $m) => $allowed === [] || in_array($m, $allowed, true))),
            $currencies,
            $capabilities->currencies->methodCurrencies,
            $limits,
            $granularity,
            $default === null ? null : strtoupper($default),
            $config->label(),
        );
    }

    /** Whether it takes `$currency`. */
    public function takes(string $currency): bool
    {
        if ($this->currencies === null) {
            return true;
        }
        foreach ($this->currencies as $taken) {
            if (strcasecmp($taken, $currency) === 0) {
                return true;
            }
        }

        return false;
    }

    /** The step amounts in `$currency` must be a multiple of. */
    public function step(string $currency): int
    {
        $step = isset($this->granularity[$currency]) ? Decoder::parseInt($this->granularity[$currency]) : null;

        return $step !== null && $step > 0 ? $step : 1;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $strings = fn (mixed $list) => is_array($list) ? array_values(array_filter($list, 'is_string')) : [];
        $methodCurrencies = [];
        foreach ((array) ($value['method_currencies'] ?? []) as $method => $list) {
            $methodCurrencies[(string) $method] = $strings($list);
        }
        $limits = [];
        foreach ((array) ($value['limits'] ?? []) as $currency => $limit) {
            $limits[(string) $currency] = Limit::fromArray((array) $limit);
        }
        $granularity = [];
        foreach ((array) ($value['granularity'] ?? []) as $currency => $step) {
            $granularity[(string) $currency] = (string) $step;
        }

        return new self(
            is_string($value['driver'] ?? null) ? $value['driver'] : '',
            ($value['configured'] ?? false) === true,
            ($value['enabled'] ?? true) !== false,
            ($value['circuit_open'] ?? false) === true,
            $strings($value['methods'] ?? []),
            is_array($value['currencies'] ?? null) ? $strings($value['currencies']) : null,
            $methodCurrencies,
            $limits,
            $granularity,
            is_string($value['default_currency'] ?? null) ? $value['default_currency'] : null,
            is_string($value['label'] ?? null) ? $value['label'] : null,
        );
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        $map = fn (array $value) => $value === [] ? new stdClass : $value;
        $out = [
            'driver' => $this->driver,
            'configured' => $this->configured,
            'enabled' => $this->enabled,
            'circuit_open' => $this->circuitOpen,
            'methods' => $this->methods,
            'currencies' => $this->currencies,
            'method_currencies' => $map($this->methodCurrencies),
            'limits' => $map(array_map(fn (Limit $limit) => (object) $limit->toArray(), $this->limits)),
            'granularity' => $map($this->granularity),
        ];
        if ($this->defaultCurrency !== null) {
            $out['default_currency'] = $this->defaultCurrency;
        }
        if ($this->label !== null) {
            $out['label'] = $this->label;
        }

        return $out;
    }
}
