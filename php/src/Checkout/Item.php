<?php

declare(strict_types=1);

namespace Egypay\Checkout;

use Egypay\Money\Money;

final class Item
{
    public function __construct(
        public string $id,
        public string $name,
        public Money $unitPrice,
        public int $quantity = 1,
        public ?string $description = null,
    ) {}

    public function totalMinor(): int
    {
        return $this->unitPrice->minor * $this->quantity;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(
            (string) $value['id'],
            (string) $value['name'],
            Money::fromArray($value['unit_price']),
            (int) $value['quantity'],
            isset($value['description']) ? (string) $value['description'] : null,
        );
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'name' => $this->name,
            'description' => $this->description,
            'unit_price' => $this->unitPrice->toArray(),
            'quantity' => $this->quantity,
        ];
    }
}
