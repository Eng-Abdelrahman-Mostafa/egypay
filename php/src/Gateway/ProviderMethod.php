<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Money\Money;
use Egypay\PaymentMethod;

/** A method the provider lists for an amount, with its service charge (R67). */
final class ProviderMethod
{
    public function __construct(
        public PaymentMethod $method,
        public string $code,
        public string $label,
        public Money $serviceCharge,
        public Money $total,
        public ?string $imageUrl = null,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'method' => $this->method->toArray(),
            'code' => $this->code,
            'label' => $this->label,
            'service_charge' => $this->serviceCharge->toArray(),
            'total' => $this->total->toArray(),
            'image_url' => $this->imageUrl,
        ];
    }
}
