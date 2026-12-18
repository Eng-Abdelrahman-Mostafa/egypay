<?php

declare(strict_types=1);

namespace Egypay\Checkout;

use Egypay\Money\Money;
use Egypay\PaymentStatus;

/** A started checkout: the provider's ids, the status and the action for the frontend. */
final class Checkout
{
    public function __construct(
        public string $provider,
        public string $reference,
        public ?string $providerReference,
        public PaymentStatus $status,
        public CheckoutAction $action,
        public Money $amount,
        public mixed $rawRequest = null,
        public mixed $rawResponse = null,
    ) {}

    public function link(): ?string
    {
        return $this->action->link();
    }

    /**
     * The JSON a frontend takes, with the link under every name frontends look for.
     *
     * @return array<string, mixed>
     */
    public function toFrontend(): array
    {
        $link = $this->link();

        return [
            'reference' => $this->reference,
            'provider' => $this->provider,
            'status' => $this->status->value,
            'amount' => $this->amount->toDecimal(),
            'amount_minor' => $this->amount->minor,
            'currency' => $this->amount->currency->code,
            'link' => $link,
            'redirect_url' => $link,
            'payment_link' => $link,
            'action' => $this->action->toArray(),
        ];
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'provider' => $this->provider,
            'reference' => $this->reference,
            'provider_reference' => $this->providerReference,
            'status' => $this->status->value,
            'action' => $this->action->toArray(),
            'amount' => $this->amount->toArray(),
            'raw_request' => $this->rawRequest,
            'raw_response' => $this->rawResponse,
        ];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(
            (string) $value['provider'],
            (string) $value['reference'],
            isset($value['provider_reference']) ? (string) $value['provider_reference'] : null,
            PaymentStatus::from((string) $value['status']),
            CheckoutAction::fromArray((array) $value['action']),
            Money::fromArray((array) $value['amount']),
            $value['raw_request'] ?? null,
            $value['raw_response'] ?? null,
        );
    }
}
