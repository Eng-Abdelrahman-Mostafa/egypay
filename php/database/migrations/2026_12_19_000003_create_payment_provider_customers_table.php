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
        Schema::create('payment_provider_customers', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('provider', 64);
            $table->string('customer', 191);
            $table->string('provider_customer_id', 191);
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'provider', 'customer'], 'payment_provider_customers_unique');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_provider_customers');
    }
};
