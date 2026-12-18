<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;

/** What a driver needs to find a payment at the provider. */
final class PaymentRef
{
    public function __construct(
        public string $reference,
        public Money $amount,
        public ?string $providerReference = null,
        public ?string $transactionId = null,
        public ?string $saveCardFor = null,
    ) {}

    public function requireProviderReference(string $driver): string
    {
        return $this->providerReference ?? throw EgypayException::invalidRequest("`{$driver}` needs the provider's payment id for `{$this->reference}`");
    }

    public function requireTransactionId(string $driver): string
    {
        return $this->transactionId ?? throw EgypayException::invalidRequest("`{$driver}` needs the provider's transaction id for `{$this->reference}`; inquire the payment first");
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $optional = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self((string) $value['reference'], Money::fromArray((array) $value['amount']), $optional('provider_reference'), $optional('transaction_id'), $optional('save_card_for'));
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'reference' => $this->reference,
            'provider_reference' => $this->providerReference,
            'transaction_id' => $this->transactionId,
            'amount' => $this->amount->toArray(),
            'save_card_for' => $this->saveCardFor,
        ];
    }
}
