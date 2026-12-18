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
        Schema::create('payment_webhook_receipts', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_key', 64)->default('');
            $table->string('provider', 64);
            $table->string('event_key', 191);
            $table->string('status', 32);
            $table->string('reference')->nullable();
            Defaults::int($table->integer('attempts'), 0);
            $table->text('event');
            $table->text('last_error')->nullable();
            Defaults::timestamp($table, 'processed_at');
            Defaults::timestamps($table);
            $table->unique(['provider', 'tenant_key', 'event_key'], 'payment_webhooks_provider_tenant_event_unique');
            $table->index(['status', 'updated_at'], 'payment_webhooks_status_updated_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_webhook_receipts');
    }
};
