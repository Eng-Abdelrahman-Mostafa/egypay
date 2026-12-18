<?php

declare(strict_types=1);

namespace Egypay\Cards;

use Illuminate\Support\Carbon;

/** A card (or other saved instrument) kept for a customer (`payment_saved_cards`). */
final class SavedCard
{
    public function __construct(
        public readonly int $id,
        public readonly string $tenantId,
        public readonly string $provider,
        public readonly string $customer,
        public readonly string $reference,
        public readonly string $status,
        public readonly ?string $token,
        public readonly ?string $tokenHash,
        public readonly ?string $lastFour,
        public readonly ?string $brand,
        public readonly ?int $expiryMonth,
        public readonly ?int $expiryYear,
        public readonly bool $isDefault,
        public readonly ?Carbon $createdAt,
        public readonly ?Carbon $updatedAt,
        public readonly ?string $providerCustomer,
        public readonly string $kind,
    ) {}

    /**
     * From a `payment_saved_cards` row.
     *
     * @param  object|array<string, mixed>  $row
     */
    public static function fromRow(object|array $row): self
    {
        $row = (array) $row;
        $text = fn (string $key): ?string => isset($row[$key]) ? (string) $row[$key] : null;
        $int = fn (string $key): ?int => isset($row[$key]) ? (int) $row[$key] : null;
        $time = fn (string $key): ?Carbon => isset($row[$key]) ? Carbon::parse((string) $row[$key]) : null;

        return new self(
            (int) $row['id'],
            (string) $row['tenant_id'],
            (string) $row['provider'],
            (string) $row['customer'],
            (string) $row['reference'],
            (string) $row['status'],
            $text('token'),
            $text('token_hash'),
            $text('last_four'),
            $text('brand'),
            $int('expiry_month'),
            $int('expiry_year'),
            (bool) ($row['is_default'] ?? false),
            $time('created_at'),
            $time('updated_at'),
            $text('provider_customer'),
            (string) ($row['kind'] ?? 'card'),
        );
    }

    /**
     * The serialized card: the token and its hash are never included.
     *
     * @return array<string, mixed>
     */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'tenant_id' => $this->tenantId,
            'provider' => $this->provider,
            'customer' => $this->customer,
            'reference' => $this->reference,
            'status' => $this->status,
            'last_four' => $this->lastFour,
            'brand' => $this->brand,
            'expiry_month' => $this->expiryMonth,
            'expiry_year' => $this->expiryYear,
            'is_default' => $this->isDefault,
            'created_at' => $this->createdAt?->toIso8601ZuluString('microsecond'),
            'updated_at' => $this->updatedAt?->toIso8601ZuluString('microsecond'),
            'provider_customer' => $this->providerCustomer,
            'kind' => $this->kind,
        ];
    }

    public function __debugInfo(): array
    {
        return ['token' => '[redacted]'] + $this->toArray();
    }
}
