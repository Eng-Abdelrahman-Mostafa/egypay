<?php

declare(strict_types=1);

namespace Egypay\Payouts;

use Egypay\Money\Currency;
use Egypay\Money\Money;
use Illuminate\Support\Carbon;

/** A stored payout (`payment_payouts`); the destination is encrypted and never serialized. */
final class Payout
{
    public function __construct(
        public readonly int $id,
        public readonly string $tenantId,
        public readonly string $provider,
        public readonly string $reference,
        public readonly string $idempotencyKey,
        public readonly int $amountMinor,
        public readonly string $currency,
        public readonly string $method,
        public readonly string $destination,
        public readonly ?string $destinationHint,
        public readonly string $status,
        public readonly ?string $providerReference,
        public readonly ?string $raw,
        public readonly ?string $lastError,
        public readonly ?Carbon $completedAt,
        public readonly ?Carbon $createdAt,
        public readonly ?Carbon $updatedAt,
    ) {}

    /**
     * From a `payment_payouts` row.
     *
     * @param  object|array<string, mixed>  $row
     */
    public static function fromRow(object|array $row): self
    {
        $row = (array) $row;
        $text = fn (string $key): ?string => isset($row[$key]) ? (string) $row[$key] : null;
        $time = fn (string $key): ?Carbon => isset($row[$key]) ? Carbon::parse((string) $row[$key]) : null;

        return new self(
            (int) $row['id'],
            (string) $row['tenant_id'],
            (string) $row['provider'],
            (string) $row['reference'],
            (string) $row['idempotency_key'],
            (int) $row['amount_minor'],
            (string) $row['currency'],
            (string) $row['method'],
            (string) $row['destination'],
            $text('destination_hint'),
            (string) $row['status'],
            $text('provider_reference'),
            $text('raw'),
            $text('last_error'),
            $time('completed_at'),
            $time('created_at'),
            $time('updated_at'),
        );
    }

    public function amount(): Money
    {
        return new Money($this->amountMinor, Currency::of($this->currency));
    }

    public function payoutStatus(): PayoutStatus
    {
        return PayoutStatus::parse($this->status);
    }

    /**
     * The serialized payout, without the destination.
     *
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'tenant_id' => $this->tenantId,
            'provider' => $this->provider,
            'reference' => $this->reference,
            'idempotency_key' => $this->idempotencyKey,
            'amount_minor' => $this->amountMinor,
            'currency' => $this->currency,
            'method' => $this->method,
            'destination_hint' => $this->destinationHint,
            'status' => $this->status,
            'provider_reference' => $this->providerReference,
            'raw' => $this->raw,
            'last_error' => $this->lastError,
            'completed_at' => $this->completedAt?->toIso8601ZuluString('microsecond'),
            'created_at' => $this->createdAt?->toIso8601ZuluString('microsecond'),
            'updated_at' => $this->updatedAt?->toIso8601ZuluString('microsecond'),
        ];
    }

    public function __debugInfo(): array
    {
        return $this->toArray();
    }
}
