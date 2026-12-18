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
        Schema::create('payment_outbox', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->bigInteger('payment_transaction_id');
            $table->string('kind', 32);
            $table->string('dedupe_key', 191);
            $table->text('payload');
            $table->string('status', 16);
            Defaults::int($table->integer('attempts'), 0);
            $table->text('last_error')->nullable();
            Defaults::timestamp($table, 'claimed_at');
            Defaults::timestamp($table, 'delivered_at');
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'dedupe_key'], 'payment_outbox_tenant_dedupe_unique');
            $table->index(['status', 'updated_at'], 'payment_outbox_status_updated_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_outbox');
    }
};
