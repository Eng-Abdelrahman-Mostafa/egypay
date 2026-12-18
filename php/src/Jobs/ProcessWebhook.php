<?php

declare(strict_types=1);

namespace Egypay\Jobs;

use Egypay\Payments;
use Egypay\Tenancy\Owner;
use Egypay\Webhooks\Webhooks;
use Illuminate\Bus\Queueable;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Bus\Dispatchable;
use Illuminate\Queue\InteractsWithQueue;

/** Processes a stored, verified webhook receipt in its owner's scope (`EGYPAY_WEBHOOK_QUEUE=true`). */
final class ProcessWebhook implements ShouldQueue
{
    use Dispatchable;
    use InteractsWithQueue;
    use Queueable;

    public int $tries = 5;

    public function __construct(public readonly int $receiptId, public readonly string $tenantId) {}

    /** @return list<int> seconds between attempts */
    public function backoff(): array
    {
        return [10, 60, 300, 1800];
    }

    public function handle(): void
    {
        $scope = Owner::fromKey($this->tenantId)->scope();
        $scope->run(fn () => (new Webhooks(Payments::current()->scope($scope)))->processReceipt($this->receiptId));
    }
}
