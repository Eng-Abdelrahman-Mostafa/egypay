<?php

declare(strict_types=1);

namespace Egypay\Store;

use Illuminate\Support\Carbon;

/** An outbox row (`payment_outbox`): events, or a mirror sync, waiting for delivery. */
final class OutboxEntry
{
    public function __construct(
        public int $id,
        public string $tenantId,
        public int $paymentTransactionId,
        public string $kind,
        public string $dedupeKey,
        public string $payload,
        public string $status,
        public int $attempts,
        public ?string $lastError,
        public ?Carbon $claimedAt,
        public ?Carbon $deliveredAt,
        public ?Carbon $createdAt,
        public ?Carbon $updatedAt,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);

        return new self(
            Row::int($row, 'id'),
            Row::str($row, 'tenant_id'),
            Row::int($row, 'payment_transaction_id'),
            Row::str($row, 'kind'),
            Row::str($row, 'dedupe_key'),
            Row::str($row, 'payload'),
            Row::str($row, 'status'),
            Row::int($row, 'attempts'),
            Row::optStr($row, 'last_error'),
            Row::time($row, 'claimed_at'),
            Row::time($row, 'delivered_at'),
            Row::time($row, 'created_at'),
            Row::time($row, 'updated_at'),
        );
    }
}
