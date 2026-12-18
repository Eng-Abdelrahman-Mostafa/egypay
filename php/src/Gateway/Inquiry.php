<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Completion;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;

/** What the provider says about a payment now. */
final class Inquiry
{
    public function __construct(
        public PaymentStatus $status,
        public string $rawStatus,
        public ?string $reference = null,
        public ?string $providerReference = null,
        public ?string $transactionId = null,
        public ?Money $amount = null,
        public ?Money $refunded = null,
        public ?PaymentMethod $method = null,
        public ?CardToken $card = null,
        public ?Completion $completion = null,
        public ?string $payerCountry = null,
        public ?Money $settled = null,
        public ?Money $customerPaid = null,
        public mixed $raw = null,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'status' => $this->status->value,
            'raw_status' => $this->rawStatus,
            'reference' => $this->reference,
            'provider_reference' => $this->providerReference,
            'transaction_id' => $this->transactionId,
            'amount' => $this->amount?->toArray(),
            'refunded' => $this->refunded?->toArray(),
            'method' => $this->method?->toArray(),
            'card' => $this->card?->toArray(),
            'completion' => $this->completion?->value,
            'payer_country' => $this->payerCountry,
            'settled' => $this->settled?->toArray(),
            'customer_paid' => $this->customerPaid?->toArray(),
            'raw' => $this->raw,
        ];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $money = fn (string $key) => isset($value[$key]) ? Money::fromArray((array) $value[$key]) : null;
        $optional = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            PaymentStatus::from((string) $value['status']),
            (string) ($value['raw_status'] ?? ''),
            $optional('reference'),
            $optional('provider_reference'),
            $optional('transaction_id'),
            $money('amount'),
            $money('refunded'),
            isset($value['method']) ? PaymentMethod::fromArray((array) $value['method']) : null,
            isset($value['card']) ? CardToken::fromArray((array) $value['card']) : null,
            isset($value['completion']) ? Completion::from((string) $value['completion']) : null,
            $optional('payer_country'),
            $money('settled'),
            $money('customer_paid'),
            $value['raw'] ?? null,
        );
    }
}
