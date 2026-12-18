<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;
use Egypay\Payments\ReconcileReport;

/** Inquire open payments not heard from for a while and apply what the providers say. */
final class ReconcileCommand extends ScopedCommand
{
    protected $signature = 'egypay:reconcile
        {--older-than= : Minutes without news (default: EGYPAY_RECONCILE_AFTER)}
        {--limit=500 : At most this many payments per owner}
        '.self::SCOPE_OPTIONS;

    protected $description = 'Reconcile open payments with their providers';

    public function handle(): int
    {
        $limit = max(1, (int) $this->option('limit'));

        return $this->forEachOwner(
            function (Payments $payments) use ($limit): ReconcileReport {
                $minutes = $this->minutes('older-than', $payments->egypay()->config()->reconcileAfterMinutes);

                return $payments->reconcile($minutes * 60, $limit);
            },
            function (string $key, mixed $report): int {
                /** @var ReconcileReport $report */
                $this->line(self::label($key).": {$report->checked} checked, {$report->changed} changed, ".count($report->failed).' failed');
                foreach ($report->failed as [$reference, $error]) {
                    $this->warn("{$reference}: {$error}");
                }

                return count($report->failed);
            },
        );
    }
}
