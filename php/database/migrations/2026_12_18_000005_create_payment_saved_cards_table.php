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
        Schema::create('payment_saved_cards', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('provider', 64);
            $table->string('customer', 191);
            $table->string('reference', 64);
            $table->string('status', 16);
            $table->text('token')->nullable();
            $table->string('token_hash', 64)->nullable();
            $table->string('last_four', 4)->nullable();
            $table->string('brand', 32)->nullable();
            $table->integer('expiry_month')->nullable();
            $table->integer('expiry_year')->nullable();
            Defaults::bool($table->boolean('is_default'), false);
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'reference'], 'payment_cards_tenant_reference_unique');
            $table->index(['tenant_id', 'provider', 'customer'], 'payment_cards_tenant_customer_index');
            $table->index(['tenant_id', 'provider', 'token_hash'], 'payment_cards_tenant_token_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_saved_cards');
    }
};
