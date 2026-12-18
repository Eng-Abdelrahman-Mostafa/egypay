<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\EgypayServiceProvider;
use Egypay\Settings\DatabaseSettings;
use Illuminate\Contracts\Console\Kernel;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use PHPUnit\Framework\Assert;
use Stancl\Tenancy\Bootstrappers\DatabaseTenancyBootstrapper;
use Stancl\Tenancy\Commands\Migrate;
use Stancl\Tenancy\Events\TenancyEnded;
use Stancl\Tenancy\Events\TenancyInitialized;
use Stancl\Tenancy\Listeners\BootstrapTenancy;
use Stancl\Tenancy\Listeners\RevertToCentralContext;
use Stancl\Tenancy\Tenancy;

/**
 * stancl/tenancy with a database per tenant on SQLite files: the central database is the runtime
 * database, each tenant gets `tenancy_db_<id>.sqlite` in a directory of its own, and entering a
 * tenant switches the default connection to stancl's `tenant` connection.
 */
final class TenantDatabases
{
    private static ?string $directory = null;

    /** Whether egypay's migrations run in each new tenant database (`tenants:migrate`). */
    private static bool $migrate = false;

    /** Install database isolation on top of {@see Tenants::install()}. */
    public static function install(bool $tenantMigrations): void
    {
        Tenants::install();
        $directory = sys_get_temp_dir().'/egypay_tenants_'.getmypid().'_'.bin2hex(random_bytes(4));
        mkdir($directory);
        self::$directory = $directory;
        self::$migrate = $tenantMigrations;
        app()->useDatabasePath($directory);
        config([
            'tenancy.tenant_model' => DatabaseTenant::class,
            'tenancy.bootstrappers' => [DatabaseTenancyBootstrapper::class],
            'tenancy.database.central_connection' => config('database.default'),
            'tenancy.database.template_tenant_connection' => null,
            'tenancy.database.prefix' => 'tenancy_db_',
            'tenancy.database.suffix' => '.sqlite',
            'tenancy.migration_parameters' => [
                '--force' => true,
                '--path' => [DatabaseSettings::migrationPath(), EgypayServiceProvider::migrationPath()],
                '--realpath' => true,
            ],
        ]);
        Event::listen(TenancyInitialized::class, BootstrapTenancy::class);
        Event::listen(TenancyEnded::class, RevertToCentralContext::class);
        // stancl's provider registers its commands for the console application it boots with;
        // registered after boot here, `tenants:migrate` is added by hand.
        app(Kernel::class)->registerCommand(app(Migrate::class));
    }

    /** A new tenant with its own database file (migrated when the install says so). */
    public static function create(?string $secret = null): DatabaseTenant
    {
        $tenant = DatabaseTenant::create($secret === null ? [] : ['egypay' => ['default' => 'fake', 'drivers' => ['fake' => ['secret' => $secret]]]]);
        $file = self::file($tenant);
        Assert::assertTrue(touch($file), "can't create {$file}");
        if (self::$migrate) {
            $status = Artisan::call('tenants:migrate', ['--tenants' => [(string) $tenant->getTenantKey()]]);
            Assert::assertSame(0, $status, Artisan::output());
        }

        return $tenant;
    }

    /** The SQLite file of a tenant's database. */
    public static function file(DatabaseTenant $tenant): string
    {
        return database_path((string) $tenant->database()->getName());
    }

    /** Rows of `$table` in a tenant's own database. */
    public static function count(DatabaseTenant $tenant, string $table): int
    {
        return Tenants::run($tenant, fn () => DB::table($table)->count());
    }

    /** Drop the tenant databases (after {@see Runtime::shutdown()} or before). */
    public static function shutdown(): void
    {
        if (function_exists('tenancy') && app()->bound(Tenancy::class) && tenancy()->initialized) {
            tenancy()->end();
        }
        DB::purge('tenant');
        if (self::$directory !== null) {
            foreach (glob(self::$directory.'/*') ?: [] as $file) {
                @unlink($file);
            }
            @rmdir(self::$directory);
            self::$directory = null;
        }
    }
}
