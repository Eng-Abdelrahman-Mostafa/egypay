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
        Schema::table('payment_intents', function (Blueprint $table): void {
            $table->text('routing_decision')->nullable();
            $table->string('rules_hash', 64)->nullable();
            $table->string('country', 2)->nullable();
            $table->text('context')->nullable();
        });
        Schema::table('payment_transactions', function (Blueprint $table): void {
            $table->bigInteger('fx_quote_id')->nullable();
            $table->bigInteger('base_amount_minor')->nullable();
            $table->string('base_currency', 3)->nullable();
            $table->string('routing_rule', 64)->nullable();
            $table->bigInteger('settled_minor')->nullable();
            $table->string('settled_currency', 3)->nullable();
            $table->string('payer_country', 2)->nullable();
            $table->bigInteger('customer_paid_minor')->nullable();
            $table->string('customer_paid_currency', 3)->nullable();
            Defaults::timestamp($table, 'completion_requested_at');
        });
        Schema::table('payment_refunds', function (Blueprint $table): void {
            $table->bigInteger('base_amount_minor')->nullable();
        });
        Schema::table('payment_saved_cards', function (Blueprint $table): void {
            $table->string('provider_customer', 191)->nullable();
            $table->string('kind', 16)->default('card');
        });
    }

    public function down(): void
    {
        Schema::table('payment_saved_cards', function (Blueprint $table): void {
            $table->dropColumn(['provider_customer', 'kind']);
        });
        Schema::table('payment_refunds', function (Blueprint $table): void {
            $table->dropColumn('base_amount_minor');
        });
        Schema::table('payment_transactions', function (Blueprint $table): void {
            $table->dropColumn(['fx_quote_id', 'base_amount_minor', 'base_currency', 'routing_rule', 'settled_minor', 'settled_currency', 'payer_country', 'customer_paid_minor', 'customer_paid_currency', 'completion_requested_at']);
        });
        Schema::table('payment_intents', function (Blueprint $table): void {
            $table->dropColumn(['routing_decision', 'rules_hash', 'country', 'context']);
        });
    }
};
