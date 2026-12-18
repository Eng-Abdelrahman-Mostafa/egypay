<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Completion;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\WebhookKind;

/** A verified webhook, normalised. */
final class WebhookEvent
{
    public function __construct(
        public string $provider,
        public PaymentStatus $status,
        public string $rawStatus,
        public string $eventKey,
        public WebhookKind $kind = WebhookKind::Payment,
        public ?string $reference = null,
        public ?string $providerReference = null,
        public ?string $transactionId = null,
        public ?Money $amount = null,
        public ?PaymentMethod $method = null,
        public ?int $signedAt = null,
        public ?CardToken $card = null,
        public ?Completion $completion = null,
        public ?string $payerCountry = null,
        public ?Dispute $dispute = null,
        public mixed $raw = null,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'provider' => $this->provider,
            'kind' => $this->kind->value,
            'reference' => $this->reference,
            'provider_reference' => $this->providerReference,
            'transaction_id' => $this->transactionId,
            'status' => $this->status->value,
            'raw_status' => $this->rawStatus,
            'amount' => $this->amount?->toArray(),
            'method' => $this->method?->toArray(),
            'event_key' => $this->eventKey,
            'signed_at' => $this->signedAt,
            'card' => $this->card?->toArray(),
            'completion' => $this->completion?->value,
            'payer_country' => $this->payerCountry,
            'dispute' => $this->dispute?->toArray(),
            'raw' => $this->raw,
        ];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $optional = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            (string) $value['provider'],
            PaymentStatus::from((string) $value['status']),
            (string) ($value['raw_status'] ?? ''),
            (string) $value['event_key'],
            WebhookKind::from((string) ($value['kind'] ?? 'payment')),
            $optional('reference'),
            $optional('provider_reference'),
            $optional('transaction_id'),
            isset($value['amount']) ? Money::fromArray((array) $value['amount']) : null,
            isset($value['method']) ? PaymentMethod::fromArray((array) $value['method']) : null,
            isset($value['signed_at']) ? (int) $value['signed_at'] : null,
            isset($value['card']) ? CardToken::fromArray((array) $value['card']) : null,
            isset($value['completion']) ? Completion::from((string) $value['completion']) : null,
            $optional('payer_country'),
            isset($value['dispute']) ? Dispute::fromArray((array) $value['dispute']) : null,
            $value['raw'] ?? null,
        );
    }
}
