<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\WebhookEvent;
use Illuminate\Support\Carbon;

/** A stored, verified webhook (`payment_webhook_receipts`): received, processing, processed, ignored or failed. */
final class WebhookReceipt
{
    public function __construct(
        public int $id,
        public string $tenantId,
        public string $provider,
        public string $eventKey,
        public string $status,
        public ?string $reference,
        public int $attempts,
        public string $event,
        public ?string $lastError,
        public ?Carbon $processedAt,
        public ?Carbon $createdAt,
        public ?Carbon $updatedAt,
        public ?Carbon $claimedAt,
        public ?string $format,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);

        return new self(
            Row::int($row, 'id'),
            Row::str($row, 'tenant_id'),
            Row::str($row, 'provider'),
            Row::str($row, 'event_key'),
            Row::str($row, 'status'),
            Row::optStr($row, 'reference'),
            Row::int($row, 'attempts'),
            Row::str($row, 'event'),
            Row::optStr($row, 'last_error'),
            Row::time($row, 'processed_at'),
            Row::time($row, 'created_at'),
            Row::time($row, 'updated_at'),
            Row::time($row, 'claimed_at'),
            Row::optStr($row, 'format'),
        );
    }

    /** The verified event. */
    public function event(): WebhookEvent
    {
        try {
            $value = json_decode($this->event, true, 512, JSON_THROW_ON_ERROR);
        } catch (\JsonException $error) {
            throw EgypayException::framework("stored webhook event: {$error->getMessage()}");
        }

        return WebhookEvent::fromArray((array) $value);
    }
}
