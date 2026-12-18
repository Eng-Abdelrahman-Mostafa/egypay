<?php

declare(strict_types=1);

use Egypay\Tenancy\TenancyBridge;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

/*
 * `tenant_key` becomes `tenant_id`. Run inside a tenant (stancl/tenancy's tenants:migrate on a
 * database-per-tenant setup), the rows already there are marked as that tenant's.
 */
return new class extends Migration
{
    private const TABLES = ['payment_transactions', 'payment_refunds', 'payment_webhook_receipts'];

    public function up(): void
    {
        foreach (self::TABLES as $name) {
            Schema::table($name, function (Blueprint $table): void {
                $table->renameColumn('tenant_key', 'tenant_id');
            });
        }
        $tenant = TenancyBridge::currentTenantId();
        if ($tenant !== null) {
            foreach (self::TABLES as $name) {
                DB::table($name)->where('tenant_id', '')->update(['tenant_id' => $tenant]);
            }
        }
    }

    public function down(): void
    {
        foreach (self::TABLES as $name) {
            Schema::table($name, function (Blueprint $table): void {
                $table->renameColumn('tenant_id', 'tenant_key');
            });
        }
    }
};
