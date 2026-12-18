<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Money\Currency;
use Egypay\Money\Money;
use Illuminate\Support\Carbon;

/** A refund (`payment_refunds`): `pending`, `succeeded` or `failed`. */
final class PaymentRefund
{
    public function __construct(
        public int $id,
        public int $paymentTransactionId,
        public string $tenantId,
        public string $refundReference,
        public ?string $idempotencyKey,
        public int $amountMinor,
        public string $currency,
        public string $status,
        public ?string $reason,
        public ?string $providerId,
        public ?string $raw,
        public ?string $lastError,
        public ?Carbon $createdAt,
        public ?Carbon $updatedAt,
        public ?int $baseAmountMinor = null,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);

        return new self(
            Row::int($row, 'id'),
            Row::int($row, 'payment_transaction_id'),
            Row::str($row, 'tenant_id'),
            Row::str($row, 'refund_reference'),
            Row::optStr($row, 'idempotency_key'),
            Row::int($row, 'amount_minor'),
            Row::str($row, 'currency'),
            Row::str($row, 'status'),
            Row::optStr($row, 'reason'),
            Row::optStr($row, 'provider_id'),
            Row::optStr($row, 'raw'),
            Row::optStr($row, 'last_error'),
            Row::time($row, 'created_at'),
            Row::time($row, 'updated_at'),
            Row::optInt($row, 'base_amount_minor'),
        );
    }

    public function amount(): Money
    {
        return new Money($this->amountMinor, Currency::of($this->currency));
    }
}
