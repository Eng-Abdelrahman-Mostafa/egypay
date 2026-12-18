<?php

declare(strict_types=1);

use Egypay\Database\Defaults;
use Illuminate\Database\Migrations\Migration;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Support\Facades\Schema;

/*
 * The spatie/laravel-settings `settings` table, which egypay reads credentials and overrides from.
 * An application that already has it (from spatie's own migration) keeps its table.
 */
return new class extends Migration
{
    public function up(): void
    {
        if (Schema::hasTable('settings')) {
            return;
        }
        Schema::create('settings', function (Blueprint $table): void {
            $table->id();
            $table->string('group');
            $table->string('name');
            Defaults::bool($table->boolean('locked'), false);
            $table->json('payload');
            Defaults::timestamps($table);
            $table->unique(['group', 'name']);
        });
    }

    public function down(): void
    {
        // The table may be shared with spatie/laravel-settings: never dropped here.
    }
};
