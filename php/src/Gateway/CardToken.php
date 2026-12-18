<?php

declare(strict_types=1);

namespace Egypay\Gateway;

/** A card (or other instrument) the provider saved for later charges (R62). */
final class CardToken
{
    public function __construct(
        public string $token,
        public ?string $lastFour = null,
        public ?string $brand = null,
        public ?int $expiryMonth = null,
        public ?int $expiryYear = null,
        public ?string $providerCustomer = null,
        public string $kind = 'card',
    ) {}

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $optional = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            (string) $value['token'],
            $optional('last_four'),
            $optional('brand'),
            isset($value['expiry_month']) ? (int) $value['expiry_month'] : null,
            isset($value['expiry_year']) ? (int) $value['expiry_year'] : null,
            $optional('provider_customer'),
            (string) ($value['kind'] ?? 'card'),
        );
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'token' => $this->token,
            'last_four' => $this->lastFour,
            'brand' => $this->brand,
            'expiry_month' => $this->expiryMonth,
            'expiry_year' => $this->expiryYear,
            'provider_customer' => $this->providerCustomer,
            'kind' => $this->kind,
        ];
    }

    public function __debugInfo(): array
    {
        return ['token' => '[redacted]', 'last_four' => $this->lastFour, 'brand' => $this->brand, 'kind' => $this->kind];
    }
}
