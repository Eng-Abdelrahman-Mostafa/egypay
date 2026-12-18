<?php

declare(strict_types=1);

namespace Egypay\Config;

use Egypay\Drivers\Drivers;

/**
 * The `egypay` configuration: the default gateway, the mode, every gateway's credentials and
 * options, the routes and the webhook, return, reconciliation and routing settings.
 *
 * `config/egypay.php` builds it from the environment with {@see fromEnv()}; every `EGYPAY_*`
 * variable keeps the name and default of the other ports (`docs/` lists them).
 */
final class EgypayConfig
{
    /**
     * @param  array<string, DriverConfig>  $drivers
     * @param  list<string>  $route
     * @param  list<string>  $callbackGateways
     */
    public function __construct(
        public string $default = 'paymob',
        public Mode $mode = Mode::Sandbox,
        public array $drivers = [],
        public string $prefix = 'egypay',
        public bool $routes = true,
        public bool $statusRoute = false,
        public string $appUrl = 'http://localhost',
        public bool $webhookQueue = false,
        public string $webhookQueueName = 'default',
        public int $webhookTolerance = 0,
        public string $successUrl = '/',
        public string $failureUrl = '/',
        public string $pendingUrl = '/',
        public int $httpTimeout = 30,
        public int $reconcileAfterMinutes = 15,
        public int $reconcileMaxAgeDays = 14,
        public Storage $storage = Storage::Central,
        public array $route = [],
        public int $circuitThreshold = 5,
        public int $circuitCooldown = 60,
        public ?string $routingRules = null,
        public ?string $routingRulesPath = null,
        public bool $routingRulesTable = false,
        public bool $routingAdminRoutes = false,
        public ?string $fxRates = null,
        public string $fxRounding = 'half_up',
        public int $fxMarkupBps = 0,
        public int $fxQuoteTtl = 1800,
        public array $callbackGateways = [],
    ) {}

    /**
     * Read the configuration from an environment lookup (`fn (string $name): ?string`), for every
     * built-in driver plus the extra gateway names in `EGYPAY_DRIVERS`.
     *
     * @param  callable(string): ?string  $env
     */
    public static function fromEnv(callable $env): self
    {
        return self::fromArray(self::arrayFromEnv($env));
    }

    /**
     * The array `config/egypay.php` holds (plain values only, so `config:cache` works).
     *
     * @param  callable(string): ?string  $env
     * @return array<string, mixed>
     */
    public static function arrayFromEnv(callable $env): array
    {
        $get = function (string $name) use ($env): ?string {
            $value = $env($name);

            return $value === null ? null : (string) $value;
        };
        $bool = function (string $name, bool $default) use ($get): bool {
            $value = $get($name);
            if ($value === null || trim($value) === '') {
                return $default;
            }

            return filter_var(trim($value), FILTER_VALIDATE_BOOLEAN, FILTER_NULL_ON_FAILURE) ?? $default;
        };
        $int = function (string $name, int $default) use ($get): int {
            $value = $get($name);

            return $value !== null && preg_match('/^\s*-?\d+\s*$/', $value) ? (int) trim($value) : $default;
        };
        $mode = Mode::tryParse((string) $get('EGYPAY_MODE')) ?? Mode::Sandbox;

        $names = array_keys(Drivers::BUILT_IN);
        foreach (self::list((string) $get('EGYPAY_DRIVERS')) as $extra) {
            $names[] = $extra;
        }
        $drivers = [];
        foreach (array_unique($names) as $name) {
            $driver = (new DriverConfig($name, $name, $mode))->readEnv($get, [], []);
            $keys = self::configKeys($driver->driver);
            $driver->readEnv($get, $keys[0], $keys[1]);
            $driver->readEnv($get, [], DriverConfig::COMMON_OPTIONS);
            $drivers[$name] = $driver->toArray();
        }

        return [
            'default' => $get('EGYPAY_DEFAULT') ?? 'paymob',
            'mode' => $mode->value,
            'prefix' => trim($get('EGYPAY_PREFIX') ?? 'egypay', '/'),
            'routes' => $bool('EGYPAY_ROUTES', true),
            'status_route' => $bool('EGYPAY_STATUS_ROUTE', false),
            'app_url' => rtrim($get('APP_URL') ?? 'http://localhost', '/'),
            'webhook' => [
                'queue' => $bool('EGYPAY_WEBHOOK_QUEUE', false),
                'queue_name' => $get('EGYPAY_WEBHOOK_QUEUE_NAME') ?? 'default',
                'tolerance' => max(0, $int('EGYPAY_WEBHOOK_TOLERANCE', 0)),
            ],
            'return' => [
                'success_url' => $get('EGYPAY_RETURN_SUCCESS_URL') ?? '/',
                'failure_url' => $get('EGYPAY_RETURN_FAILURE_URL') ?? '/',
                'pending_url' => $get('EGYPAY_RETURN_PENDING_URL') ?? '/',
            ],
            'http_timeout' => max(1, $int('EGYPAY_HTTP_TIMEOUT', 30)),
            'reconcile_after' => max(0, $int('EGYPAY_RECONCILE_AFTER', 15)),
            'reconcile_max_age_days' => max(0, $int('EGYPAY_RECONCILE_MAX_AGE_DAYS', 14)),
            // null when unset: central, or scoped when the provider's migrations are ignored
            'storage' => trim((string) $get('EGYPAY_STORAGE')) === '' ? null : (Storage::tryParse((string) $get('EGYPAY_STORAGE')) ?? Storage::Central)->value,
            'routing' => [
                'route' => self::list((string) $get('EGYPAY_ROUTE')),
                'circuit_threshold' => max(0, $int('EGYPAY_CIRCUIT_THRESHOLD', 5)),
                'circuit_cooldown' => max(0, $int('EGYPAY_CIRCUIT_COOLDOWN', 60)),
                'rules' => $get('EGYPAY_ROUTING_RULES'),
                'rules_path' => $get('EGYPAY_ROUTING_RULES_PATH'),
                'rules_table' => $bool('EGYPAY_ROUTING_RULES_TABLE', false),
                'admin_routes' => $bool('EGYPAY_ROUTING_ADMIN_ROUTES', false),
                'fx_rates' => $get('EGYPAY_FX_RATES'),
                'fx_rounding' => $get('EGYPAY_FX_ROUNDING') ?? 'half_up',
                'fx_markup_bps' => max(0, $int('EGYPAY_FX_MARKUP_BPS', 0)),
                'fx_quote_ttl' => max(60, $int('EGYPAY_FX_QUOTE_TTL', 1800)),
            ],
            'callback_gateways' => self::list((string) $get('EGYPAY_CALLBACK_GATEWAYS')),
            'drivers' => $drivers,
        ];
    }

    /** @param  array<string, mixed>  $value  the `egypay` config section */
    public static function fromArray(array $value): self
    {
        $mode = Mode::tryParse((string) ($value['mode'] ?? 'sandbox')) ?? Mode::Sandbox;
        $drivers = [];
        foreach ((array) ($value['drivers'] ?? []) as $name => $driver) {
            if ($driver instanceof DriverConfig) {
                $drivers[(string) $name] = $driver;

                continue;
            }
            $driver = (array) $driver;
            $driver['name'] ??= (string) $name;
            $driver['driver'] ??= (string) $name;
            $driver['mode'] ??= $mode->value;
            $config = DriverConfig::fromArray($driver);
            $config->mode = Mode::tryParse((string) $driver['mode']) ?? $mode;
            $drivers[(string) $name] = $config;
        }
        $webhook = (array) ($value['webhook'] ?? []);
        $return = (array) ($value['return'] ?? []);
        $routing = (array) ($value['routing'] ?? []);

        return new self(
            default: (string) ($value['default'] ?? 'paymob'),
            mode: $mode,
            drivers: $drivers,
            prefix: trim((string) ($value['prefix'] ?? 'egypay'), '/'),
            routes: (bool) ($value['routes'] ?? true),
            statusRoute: (bool) ($value['status_route'] ?? false),
            appUrl: rtrim((string) ($value['app_url'] ?? 'http://localhost'), '/'),
            webhookQueue: (bool) ($webhook['queue'] ?? false),
            webhookQueueName: (string) ($webhook['queue_name'] ?? 'default'),
            webhookTolerance: (int) ($webhook['tolerance'] ?? 0),
            successUrl: (string) ($return['success_url'] ?? '/'),
            failureUrl: (string) ($return['failure_url'] ?? '/'),
            pendingUrl: (string) ($return['pending_url'] ?? '/'),
            httpTimeout: (int) ($value['http_timeout'] ?? 30),
            reconcileAfterMinutes: (int) ($value['reconcile_after'] ?? 15),
            reconcileMaxAgeDays: (int) ($value['reconcile_max_age_days'] ?? 14),
            storage: Storage::tryParse((string) ($value['storage'] ?? 'central')) ?? Storage::Central,
            route: array_values(array_map('strval', (array) ($routing['route'] ?? []))),
            circuitThreshold: (int) ($routing['circuit_threshold'] ?? 5),
            circuitCooldown: (int) ($routing['circuit_cooldown'] ?? 60),
            routingRules: isset($routing['rules']) ? (string) $routing['rules'] : null,
            routingRulesPath: isset($routing['rules_path']) ? (string) $routing['rules_path'] : null,
            routingRulesTable: (bool) ($routing['rules_table'] ?? false),
            routingAdminRoutes: (bool) ($routing['admin_routes'] ?? false),
            fxRates: isset($routing['fx_rates']) ? (string) $routing['fx_rates'] : null,
            fxRounding: (string) ($routing['fx_rounding'] ?? 'half_up'),
            fxMarkupBps: (int) ($routing['fx_markup_bps'] ?? 0),
            fxQuoteTtl: (int) ($routing['fx_quote_ttl'] ?? 1800),
            callbackGateways: array_values(array_map('strval', (array) ($value['callback_gateways'] ?? []))),
        );
    }

    /** The config of gateway `name`, or a bare config using the driver of that name. */
    public function driver(string $name): DriverConfig
    {
        if (isset($this->drivers[$name])) {
            return clone $this->drivers[$name];
        }

        return new DriverConfig($name, $name, $this->mode);
    }

    /** Add or replace a gateway config. */
    public function withDriver(DriverConfig $driver): self
    {
        $this->drivers[$driver->name] = $driver;

        return $this;
    }

    public function withDefault(string $name): self
    {
        $this->default = $name;

        return $this;
    }

    public function withStorage(Storage $storage): self
    {
        $this->storage = $storage;

        return $this;
    }

    /**
     * A comma-separated list, trimmed, empty entries dropped.
     *
     * @return list<string>
     */
    public static function list(string $value): array
    {
        return array_values(array_filter(array_map('trim', explode(',', $value)), fn (string $part) => $part !== ''));
    }

    /** @return array{0: list<string>, 1: list<string>} the secret and option keys of a driver */
    private static function configKeys(string $driver): array
    {
        $class = Drivers::BUILT_IN[$driver] ?? null;
        if ($class === null || ! class_exists($class)) {
            return [[], []];
        }
        $gateway = new $class;
        $keys = $gateway->configKeys();

        return [$keys->secrets, $keys->options];
    }
}
