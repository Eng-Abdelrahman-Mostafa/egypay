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
        Schema::create('payment_refunds', function (Blueprint $table): void {
            $table->id();
            $table->bigInteger('payment_transaction_id');
            $table->string('tenant_key', 64)->default('');
            $table->string('refund_reference', 64);
            $table->string('idempotency_key')->nullable();
            $table->bigInteger('amount_minor');
            $table->string('currency', 3);
            $table->string('status', 32);
            $table->string('reason')->nullable();
            $table->string('provider_id')->nullable();
            $table->text('raw')->nullable();
            $table->text('last_error')->nullable();
            Defaults::timestamps($table);
            $table->index(['payment_transaction_id'], 'payment_refunds_tx_index');
            $table->unique(['tenant_key', 'refund_reference'], 'payment_refunds_tenant_reference_unique');
            $table->unique(['payment_transaction_id', 'idempotency_key'], 'payment_refunds_tx_idempotency_unique');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_refunds');
    }
};
