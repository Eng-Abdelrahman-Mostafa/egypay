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
        Schema::create('payment_intents', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('reference', 64);
            $table->string('idempotency_key')->nullable();
            $table->string('fingerprint', 64)->nullable();
            $table->bigInteger('amount_minor');
            $table->string('currency', 3);
            $table->string('status', 32);
            $table->string('description')->nullable();
            $table->text('customer')->nullable();
            $table->text('items')->nullable();
            $table->text('metadata')->nullable();
            $table->text('options')->nullable();
            $table->string('beneficiary_id', 64)->default('');
            $table->bigInteger('paid_transaction_id')->nullable();
            Defaults::timestamp($table, 'paid_at');
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'reference'], 'payment_intents_tenant_reference_unique');
            $table->unique(['tenant_id', 'idempotency_key'], 'payment_intents_tenant_idempotency_unique');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_intents');
    }
};
