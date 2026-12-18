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
        Schema::create('payment_routing_rules', function (Blueprint $table): void {
            $table->id();
            $table->string('tenant_id', 64)->default('');
            $table->string('rule_id', 64);
            Defaults::int($table->integer('position'), 0);
            Defaults::int($table->bigInteger('priority'), 0);
            Defaults::bool($table->boolean('enabled'), true);
            Defaults::bool($table->boolean('locked'), false);
            $table->text('body');
            Defaults::int($table->integer('version'), 1);
            $table->string('updated_by', 191)->nullable();
            Defaults::timestamps($table);
            $table->unique(['tenant_id', 'rule_id'], 'payment_routing_rules_tenant_rule_unique');
            $table->index(['tenant_id', 'enabled'], 'payment_routing_rules_tenant_enabled_index');
        });
    }

    public function down(): void
    {
        Schema::dropIfExists('payment_routing_rules');
    }
};
