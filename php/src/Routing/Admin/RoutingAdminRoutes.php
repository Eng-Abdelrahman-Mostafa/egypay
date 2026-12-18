<?php

declare(strict_types=1);

namespace Egypay\Routing\Admin;

use Illuminate\Support\Facades\Route;

/** The routing admin routes under `/{prefix}/routing` (register them yourself when routes are off). */
final class RoutingAdminRoutes
{
    public static function register(string $prefix = 'egypay'): void
    {
        Route::prefix(trim($prefix, '/').'/routing')->name('egypay.routing.')->group(function (): void {
            Route::post('simulate/{tenant?}', [RoutingAdminController::class, 'simulate'])->name('simulate');
            Route::post('validate/{tenant?}', [RoutingAdminController::class, 'validate'])->name('validate');
            Route::get('rules/{tenant?}', [RoutingAdminController::class, 'rules'])->name('rules');
            Route::put('rules/{id}/{tenant?}', [RoutingAdminController::class, 'put'])->name('rules.put');
        });
    }
}
