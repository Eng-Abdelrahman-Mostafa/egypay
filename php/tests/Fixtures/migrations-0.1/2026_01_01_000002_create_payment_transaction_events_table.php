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
        Schema::create('payment_transaction_events', function (Blueprint $table): void {
            $table->id();
            $table->bigInteger('payment_transaction_id');
            $table->string('from_status', 32)->nullable();
            $table->string('to_status', 32);
            $table->string('source', 32);
            $table->string('raw_status')->nullable();
            $table->text('note')->nullable();
            $table->text('payload')->nullable();
            Defaults::timestamp($table, 'created_at');
            $table->index(['payment_transaction_id'], 'payment_tx_events_tx_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_transaction_events');
    }
};
