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
        Schema::create('payment_transactions', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_key', 64)->default('');
            $table->string('provider', 64);
            $table->string('driver', 64);
            $table->string('reference', 64);
            $table->string('provider_reference')->nullable();
            $table->string('transaction_id')->nullable();
            $table->string('idempotency_key')->nullable();
            $table->string('fingerprint', 64)->nullable();
            $table->bigInteger('amount_minor');
            Defaults::int($table->bigInteger('refunded_minor'), 0);
            $table->string('currency', 3);
            $table->string('status', 32);
            $table->string('raw_status')->nullable();
            $table->string('method')->nullable();
            $table->string('description')->nullable();
            $table->text('action')->nullable();
            $table->text('customer')->nullable();
            $table->text('metadata')->nullable();
            $table->text('raw_request')->nullable();
            $table->text('raw_response')->nullable();
            $table->text('last_error')->nullable();
            foreach (['authorized_at', 'paid_at', 'failed_at', 'refunded_at', 'voided_at', 'expired_at', 'cancelled_at'] as $column) {
                Defaults::timestamp($table, $column);
            }
            Defaults::timestamps($table);
            $table->unique(['tenant_key', 'reference'], 'payment_tx_tenant_reference_unique');
            $table->unique(['tenant_key', 'idempotency_key'], 'payment_tx_tenant_idempotency_unique');
            $table->index(['tenant_key', 'provider', 'provider_reference'], 'payment_tx_tenant_provider_ref_index');
            $table->index(['tenant_key', 'provider', 'transaction_id'], 'payment_tx_tenant_provider_txn_index');
            $table->index(['status', 'created_at'], 'payment_tx_status_created_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_transactions');
    }
};
