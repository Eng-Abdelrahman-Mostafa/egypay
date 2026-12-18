<?php

declare(strict_types=1);

namespace Egypay\Jobs;

use Egypay\Payments;
use Egypay\Tenancy\Owner;
use Illuminate\Bus\Queueable;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Bus\Dispatchable;
use Illuminate\Queue\InteractsWithQueue;

/** Reconciles one owner's open payments (`reconcile_after` minutes without news, 500 at most). */
final class Reconcile implements ShouldQueue
{
    use Dispatchable;
    use InteractsWithQueue;
    use Queueable;

    public int $tries = 3;

    public function __construct(public readonly string $tenantId) {}

    /** @return list<int> seconds between attempts */
    public function backoff(): array
    {
        return [60, 300];
    }

    public function handle(): void
    {
        $scope = Owner::fromKey($this->tenantId)->scope();
        $scope->run(function () use ($scope): void {
            $payments = Payments::current()->scope($scope);
            $minutes = min($payments->egypay()->config()->reconcileAfterMinutes, 52_560_000);
            $payments->reconcile($minutes * 60, 500);
        });
    }
}
