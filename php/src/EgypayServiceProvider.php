<?php

declare(strict_types=1);

namespace Egypay;

use Closure;
use Egypay\Config\EgypayConfig;
use Egypay\Console\DeliverOutboxCommand;
use Egypay\Console\ListDriversCommand;
use Egypay\Console\ReconcileCommand;
use Egypay\Console\RetryWebhooksCommand;
use Egypay\Gateway\HttpKeyStore;
use Egypay\Gateway\KeyStore;
use Egypay\Http\Controllers\EgypayController;
use Illuminate\Support\Env;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Route;
use Spatie\LaravelPackageTools\Package;
use Spatie\LaravelPackageTools\PackageServiceProvider;

/**
 * Registers the `egypay` config, the payment tables' migrations, the manager (singleton, facade
 * `Egypay\Facades\Egypay`), the webhook, callback, return and status routes (unless
 * `EGYPAY_ROUTES=false`) and the `egypay:*` commands.
 */
final class EgypayServiceProvider extends PackageServiceProvider
{
    private static bool $runsMigrations = true;

    private static bool $registersRoutes = true;

    /** Environment variables egypay no longer reads, and what replaced them. */
    public const REMOVED_ENV = [
        'EGYPAY_DB_CONNECTION' => 'EGYPAY_DB_CONNECTION is no longer read (egypay 0.2): payment rows follow EGYPAY_STORAGE (central or scoped); see the upgrade guide',
    ];

    /**
     * Don't run egypay's migrations on the central database (one database per tenant with the
     * payment tables only in the tenant databases: add {@see migrationPath()} to stancl/tenancy's
     * tenant migrations). Without `EGYPAY_STORAGE`, storage then follows the tenant connection
     * (`scoped`). Call it before the application boots (in a service provider's `register()`).
     */
    public static function ignoreMigrations(bool $ignore = true): void
    {
        self::$runsMigrations = ! $ignore;
    }

    /**
     * Don't register egypay's routes (nor the routing admin routes): call {@see routes()} from a
     * route file of your own. Call it before the application boots.
     */
    public static function ignoreRoutes(bool $ignore = true): void
    {
        self::$registersRoutes = ! $ignore;
    }

    /**
     * Log a warning for every removed `EGYPAY_*` variable that is still set (non-empty), and
     * return the warnings.
     *
     * @param  (Closure(string): ?string)|null  $env  reads a variable (default: the environment)
     * @return list<string>
     */
    public static function warnAboutRemovedEnv(?Closure $env = null): array
    {
        $env ??= function (string $name): ?string {
            $value = Env::get($name);

            return is_scalar($value) ? (string) $value : null;
        };
        $warnings = [];
        foreach (self::REMOVED_ENV as $name => $warning) {
            $value = $env($name);
            if ($value !== null && $value !== '') {
                Log::warning($warning);
                $warnings[] = $warning;
            }
        }

        return $warnings;
    }

    /** Whether the provider runs egypay's migrations on the central database. */
    public static function runsCentralMigrations(): bool
    {
        return self::$runsMigrations;
    }

    /** The directory of egypay's migrations (for `tenancy.migration_parameters`' `--path`). */
    public static function migrationPath(): string
    {
        return dirname(__DIR__).'/database/migrations';
    }

    public function configurePackage(Package $package): void
    {
        $package
            ->name('egypay')
            ->hasConfigFile()
            ->discoversMigrations()
            ->runsMigrations()
            ->hasCommands([
                ListDriversCommand::class,
                ReconcileCommand::class,
                RetryWebhooksCommand::class,
                DeliverOutboxCommand::class,
                Console\RoutingSimulateCommand::class,
                Console\RoutingValidateCommand::class,
                Console\RoutingExportCommand::class,
            ]);
    }

    public function packageRegistered(): void
    {
        $this->app->singleton(EgypayConfig::class, function ($app): EgypayConfig {
            /** @var array<string, mixed> $config */
            $config = (array) $app['config']->get('egypay', []);

            $egypay = EgypayConfig::fromArray($config);
            // Tables only in tenant databases and no explicit storage: follow the tenant connection.
            if (! self::$runsMigrations && ($config['storage'] ?? null) === null) {
                $egypay->withStorage(Config\Storage::Scoped);
            }

            return $egypay;
        });
        $this->app->bind(KeyStore::class, HttpKeyStore::class);
        $this->app->singleton(Egypay::class, function ($app): Egypay {
            $egypay = Egypay::fromConfig($app->make(EgypayConfig::class));
            $egypay->setKeyStore($app->make(KeyStore::class));

            return $egypay;
        });
        $this->app->alias(Egypay::class, 'egypay');
        // The settings providers (group `egypay` and others): bind your own list to replace the
        // defaults (a tenant's `data.egypay` with stancl/tenancy, nothing otherwise).
        $this->app->singletonIf(Settings\SettingsProviders::class, fn (): Settings\SettingsProviders => Settings\SettingsProviders::defaults());
        $this->app->bind(Payments::class, fn ($app) => new Payments($app->make(Egypay::class), Tenancy\Scope::current()));
        // Saved cards and provider customers in the payment tables (bind your own to replace).
        $this->app->bindIf(Cards\CardHooks::class, Cards\DatabaseCardHooks::class);
    }

    public function bootingPackage(): void
    {
        $this->package->runsMigrations(self::$runsMigrations);
    }

    public function packageBooted(): void
    {
        $this->publishes([Settings\DatabaseSettings::migrationPath() => database_path('migrations')], 'egypay-settings-migration');
        self::warnAboutRemovedEnv();
        if (! self::$registersRoutes || $this->app->routesAreCached() || ! (bool) config('egypay.routes', true)) {
            return;
        }
        self::routes((string) config('egypay.prefix', 'egypay'));
    }

    /**
     * Register egypay's routes (for `EGYPAY_ROUTES=false` and a route file of your own). Register
     * them outside the `web` and `api` middleware groups: no CSRF check or body-reading
     * middleware may touch a webhook's raw bytes.
     */
    public static function routes(string $prefix = 'egypay'): void
    {
        Route::prefix(trim($prefix, '/'))->name('egypay.')->group(function (): void {
            Route::any('webhooks/{driver}/{tenant?}', [EgypayController::class, 'webhook'])->name('webhook');
            Route::any('callback/{tenant?}', [EgypayController::class, 'callback'])->name('callback');
            Route::match(['GET', 'POST'], 'return/{driver}/{tenant?}', [EgypayController::class, 'return'])->name('return');
            Route::get('transactions/{reference}/{tenant?}', [EgypayController::class, 'status'])->name('status');
        });
        // The routing admin endpoints, only when enabled (EGYPAY_ROUTING_ADMIN_ROUTES=true).
        if ((bool) config('egypay.routing.admin_routes', false)) {
            Routing\Admin\RoutingAdminRoutes::register($prefix);
        }
    }
}
