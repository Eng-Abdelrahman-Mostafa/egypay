<?php

declare(strict_types=1);

use Egypay\Database\Defaults;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::create('payment_payouts', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('provider', 64);
            $table->string('reference', 64);
            $table->string('idempotency_key', 191);
            $table->bigInteger('amount_minor');
            $table->string('currency', 3);
            $table->string('method', 32);
            $table->text('destination');
            $table->string('destination_hint', 64)->nullable();
            $table->string('status', 16);
            $table->string('provider_reference')->nullable();
            $table->text('raw')->nullable();
            $table->text('last_error')->nullable();
            Defaults::timestamp($table, 'completed_at');
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'reference'], 'payment_payouts_tenant_reference_unique');
            $table->unique(['tenant_id', 'idempotency_key'], 'payment_payouts_tenant_idempotency_unique');
            $table->index(['status', 'updated_at'], 'payment_payouts_status_updated_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_payouts');
    }
};
