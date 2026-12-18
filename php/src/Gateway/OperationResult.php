<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Money\Money;
use Egypay\OperationStatus;

/** The outcome of a refund, void, capture or cancel. */
final class OperationResult
{
    public function __construct(
        public OperationStatus $status,
        public ?string $providerId,
        public Money $amount,
        public mixed $raw = null,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return ['status' => $this->status->value, 'provider_id' => $this->providerId, 'amount' => $this->amount->toArray(), 'raw' => $this->raw];
    }
}
