<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Config\EgypayConfig;
use Egypay\Egypay;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema as Builder;
use Stancl\Tenancy\Database\Models\Tenant;
use Stancl\Tenancy\TenancyServiceProvider;

/** stancl/tenancy on one shared database (rows carry tenant_id; '' is central). */
final class Tenants
{
    /** Register tenancy without bootstrappers, on the runtime database, with the tenants table. */
    public static function install(): void
    {
        config(['tenancy.bootstrappers' => [], 'tenancy.central_domains' => ['central.test']]);
        app()->register(TenancyServiceProvider::class);
        config(['tenancy.bootstrappers' => [], 'tenancy.database.central_connection' => config('database.default')]);
        if (! Builder::hasTable('tenants')) {
            Builder::create('tenants', function (Blueprint $table): void {
                $table->string('id')->primary();
                $table->timestamps();
                $table->json('data')->nullable();
            });
        }
        app()->forgetInstance(EgypayConfig::class);
        app()->forgetInstance(Egypay::class);
    }

    /** A new tenant, with its own `fake` secret when given. */
    public static function create(?string $secret = null): Tenant
    {
        $attributes = $secret === null ? [] : ['egypay' => ['default' => 'fake', 'drivers' => ['fake' => ['secret' => $secret]]]];

        return Tenant::create($attributes);
    }

    /**
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public static function run(Tenant $tenant, callable $callback): mixed
    {
        return $tenant->run(fn () => $callback());
    }
}
