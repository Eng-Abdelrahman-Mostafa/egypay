<?php

declare(strict_types=1);

namespace Egypay\Store;

use Illuminate\Support\Carbon;

/** A row of a payment's status history (`payment_transaction_events`). */
final class TransactionEvent
{
    public function __construct(
        public int $id,
        public string $tenantId,
        public int $paymentTransactionId,
        public ?string $fromStatus,
        public string $toStatus,
        public string $source,
        public ?string $rawStatus,
        public ?string $note,
        public ?string $payload,
        public ?Carbon $createdAt,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);

        return new self(
            Row::int($row, 'id'),
            Row::str($row, 'tenant_id'),
            Row::int($row, 'payment_transaction_id'),
            Row::optStr($row, 'from_status'),
            Row::str($row, 'to_status'),
            Row::str($row, 'source'),
            Row::optStr($row, 'raw_status'),
            Row::optStr($row, 'note'),
            Row::optStr($row, 'payload'),
            Row::time($row, 'created_at'),
        );
    }
}
