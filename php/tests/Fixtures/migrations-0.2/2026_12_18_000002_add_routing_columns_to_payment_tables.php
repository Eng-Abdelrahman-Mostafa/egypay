<?php

declare(strict_types=1);

use Egypay\Database\Defaults;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Schema;

return new class extends Migration
{
    public function up(): void
    {
        Schema::table('payment_transactions', function (Blueprint $table): void {
            $table->bigInteger('intent_id')->nullable();
            $table->string('collector', 16)->default('');
            $table->string('beneficiary_id', 64)->default('');
            $table->string('mirror_of', 64)->nullable();
            Defaults::bool($table->boolean('needs_review'), false);
            $table->text('review_reason')->nullable();
            $table->bigInteger('paid_minor')->nullable();
            $table->index(['tenant_id', 'intent_id'], 'payment_tx_tenant_intent_index');
            $table->index(['beneficiary_id'], 'payment_tx_beneficiary_index');
        });
        Schema::table('payment_transaction_events', function (Blueprint $table): void {
            $table->string('tenant_id', 64)->default('');
        });
        DB::statement(
            'UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM '
            .'payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), \'\')'
        );
        Schema::table('payment_webhook_receipts', function (Blueprint $table): void {
            Defaults::timestamp($table, 'claimed_at');
            $table->string('format', 64)->nullable();
        });
    }

    public function down(): void
    {
        Schema::table('payment_webhook_receipts', function (Blueprint $table): void {
            $table->dropColumn(['claimed_at', 'format']);
        });
        Schema::table('payment_transaction_events', function (Blueprint $table): void {
            $table->dropColumn('tenant_id');
        });
        Schema::table('payment_transactions', function (Blueprint $table): void {
            $table->dropIndex('payment_tx_tenant_intent_index');
            $table->dropIndex('payment_tx_beneficiary_index');
            $table->dropColumn(['intent_id', 'collector', 'beneficiary_id', 'mirror_of', 'needs_review', 'review_reason', 'paid_minor']);
        });
    }
};
