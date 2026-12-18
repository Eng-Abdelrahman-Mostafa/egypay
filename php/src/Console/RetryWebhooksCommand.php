<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;
use Egypay\Webhooks\Webhooks;

/** Process stored webhooks whose processing failed (or never ran). */
final class RetryWebhooksCommand extends ScopedCommand
{
    protected $signature = 'egypay:webhooks:retry
        {--older-than=1 : Minutes since the last attempt}
        {--limit=500 : At most this many receipts per owner}
        {--max-attempts=20 : Skip receipts tried this many times}
        '.self::SCOPE_OPTIONS;

    protected $description = 'Retry failed webhook processing';

    public function handle(): int
    {
        $minutes = $this->minutes('older-than', 1);
        $limit = max(1, (int) $this->option('limit'));
        $max = max(1, (int) $this->option('max-attempts'));

        return $this->forEachOwner(
            fn (Payments $payments) => (new Webhooks($payments))->retryFailed($minutes * 60, $limit, $max),
            function (string $key, mixed $result): int {
                /** @var array{0: int, 1: int} $result */
                $this->line(self::label($key).": {$result[0]} retried, {$result[1]} processed");

                return $result[0] - $result[1];
            },
        );
    }
}
