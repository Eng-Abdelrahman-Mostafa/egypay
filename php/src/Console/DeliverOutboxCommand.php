<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;

/** Deliver payment events whose delivery failed (a listener threw, or the process died after the commit). */
final class DeliverOutboxCommand extends ScopedCommand
{
    protected $signature = 'egypay:outbox
        {--older-than=1 : Minutes since the row was written or last tried}
        {--limit=500 : At most this many rows per owner}
        '.self::SCOPE_OPTIONS;

    protected $description = 'Deliver pending payment events';

    public function handle(): int
    {
        $minutes = $this->minutes('older-than', 1);
        $limit = max(1, (int) $this->option('limit'));

        return $this->forEachOwner(
            fn (Payments $payments) => $payments->deliverOutbox($minutes * 60, $limit),
            function (string $key, mixed $result): int {
                /** @var array{0: int, 1: int} $result */
                $this->line(self::label($key).": {$result[0]} pending, {$result[1]} delivered");

                return $result[0] - $result[1];
            },
        );
    }
}
