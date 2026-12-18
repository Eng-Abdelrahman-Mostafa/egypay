<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Operation;

/** What a driver can do. */
final class Capabilities
{
    /**
     * @param  list<Operation>  $operations  operations with a provider API
     * @param  list<string>  $methods  method kinds the provider offers
     * @param  bool  $signatureCoversOutcome  the webhook signature covers the status and the amount
     * @param  bool  $signedTimestamp  the webhook signature covers a timestamp (replay window)
     */
    public function __construct(
        public array $operations,
        public array $methods,
        public bool $signatureCoversOutcome = true,
        public bool $signedTimestamp = false,
        public bool $partialRefunds = true,
        public CurrencyFacts $currencies = new CurrencyFacts,
    ) {}

    public function supports(Operation $operation): bool
    {
        return in_array($operation, $this->operations, true);
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'operations' => array_map(fn (Operation $operation) => $operation->value, $this->operations),
            'methods' => $this->methods,
            'signature_covers_outcome' => $this->signatureCoversOutcome,
            'signed_timestamp' => $this->signedTimestamp,
            'partial_refunds' => $this->partialRefunds,
            'currencies' => $this->currencies->toArray(),
        ];
    }
}
