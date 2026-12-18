<?php

declare(strict_types=1);

namespace Egypay\Checkout;

final class Customer
{
    public function __construct(
        public string $firstName = '',
        public string $lastName = '',
        public string $email = '',
        public string $phone = '',
        public ?string $id = null,
        public ?string $city = null,
        public ?string $street = null,
        public ?string $country = null,
    ) {}

    public function fullName(): string
    {
        return trim($this->firstName.' '.$this->lastName);
    }

    public function firstNameOrNa(): string
    {
        return trim($this->firstName) === '' ? 'NA' : $this->firstName;
    }

    public function lastNameOrNa(): string
    {
        return trim($this->lastName) === '' ? 'NA' : $this->lastName;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $optional = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            (string) ($value['first_name'] ?? ''),
            (string) ($value['last_name'] ?? ''),
            (string) ($value['email'] ?? ''),
            (string) ($value['phone'] ?? ''),
            $optional('id'),
            $optional('city'),
            $optional('street'),
            $optional('country'),
        );
    }

    /** @return array<string, ?string> */
    public function toArray(): array
    {
        return [
            'id' => $this->id,
            'first_name' => $this->firstName,
            'last_name' => $this->lastName,
            'email' => $this->email,
            'phone' => $this->phone,
            'city' => $this->city,
            'street' => $this->street,
            'country' => $this->country,
        ];
    }
}
