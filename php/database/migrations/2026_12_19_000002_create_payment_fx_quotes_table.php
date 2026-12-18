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
        Schema::create('payment_fx_quotes', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('reference', 32);
            $table->bigInteger('intent_id');
            Defaults::int($table->integer('generation'), 1);
            $table->bigInteger('base_minor');
            $table->string('base_currency', 3);
            $table->string('presentment_currency', 3);
            $table->string('rate', 64);
            $table->string('per', 64);
            $table->string('rate_date', 10)->nullable();
            $table->string('rate_provider', 64);
            $table->string('rounding', 16);
            Defaults::int($table->integer('markup_bps'), 0);
            $table->dateTime('expires_at', 6);
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'reference'], 'payment_fx_quotes_tenant_reference_unique');
            $table->unique(['tenant_id', 'intent_id', 'presentment_currency', 'generation'], 'payment_fx_quotes_intent_currency_unique');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_fx_quotes');
    }
};
