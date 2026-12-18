<?php

declare(strict_types=1);

namespace Egypay\Checkout;

use Egypay\Exceptions\EgypayException;
use Egypay\Language;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\Support\Json;

/** What a checkout asks the provider for. */
final class CheckoutRequest
{
    /**
     * @param  list<Item>  $items
     * @param  list<PaymentMethod>  $methods
     * @param  array<string, mixed>  $metadata
     * @param  array<string, mixed>  $options
     */
    public function __construct(
        public Money $amount,
        public string $reference = '',
        public ?string $description = null,
        public Customer $customer = new Customer,
        public array $items = [],
        public array $methods = [],
        public ?string $returnUrl = null,
        public ?string $webhookUrl = null,
        public Language $language = Language::Ar,
        public ?int $expiresIn = null,
        public array $metadata = [],
        public array $options = [],
        public ?string $idempotencyKey = null,
        public ?string $onBehalfOf = null,
    ) {
        if ($this->reference === '') {
            $this->reference = self::newReference();
        }
    }

    public static function make(Money $amount): self
    {
        return new self($amount);
    }

    public function reference(string $reference): self
    {
        $this->reference = $reference;

        return $this;
    }

    public function description(string $description): self
    {
        $this->description = $description;

        return $this;
    }

    public function customer(Customer $customer): self
    {
        $this->customer = $customer;

        return $this;
    }

    public function item(Item $item): self
    {
        $this->items[] = $item;

        return $this;
    }

    public function method(PaymentMethod $method): self
    {
        $this->methods[] = $method;

        return $this;
    }

    public function returnUrl(string $url): self
    {
        $this->returnUrl = $url;

        return $this;
    }

    public function webhookUrl(string $url): self
    {
        $this->webhookUrl = $url;

        return $this;
    }

    public function language(Language $language): self
    {
        $this->language = $language;

        return $this;
    }

    public function expiresIn(int $seconds): self
    {
        $this->expiresIn = $seconds;

        return $this;
    }

    public function metadata(string $key, mixed $value): self
    {
        $this->metadata[$key] = $value;

        return $this;
    }

    public function option(string $key, mixed $value): self
    {
        $this->options[$key] = $value;

        return $this;
    }

    public function onBehalfOf(string|int $tenant): self
    {
        $this->onBehalfOf = (string) $tenant;

        return $this;
    }

    /** Keep the card for later charges (when the payment succeeds). */
    public function saveCard(): self
    {
        return $this->option('save_card', true);
    }

    public function idempotencyKey(string $key): self
    {
        $this->idempotencyKey = $key;

        return $this;
    }

    /** A non-blank string option. */
    public function optionString(string $key): ?string
    {
        $value = $this->options[$key] ?? null;

        return is_string($value) && trim($value) !== '' ? $value : null;
    }

    public function primaryMethod(): ?PaymentMethod
    {
        return $this->methods[0] ?? null;
    }

    /** @return list<Item> the items, or one item for the whole amount */
    public function itemsOrTotal(): array
    {
        if ($this->items !== []) {
            return $this->items;
        }

        return [new Item($this->reference, $this->description ?? "Payment {$this->reference}", $this->amount, 1)];
    }

    public function validate(): void
    {
        if ($this->amount->minor <= 0) {
            throw EgypayException::invalidRequest("the amount must be positive, got {$this->amount}");
        }
        if (trim($this->reference) === '' || strlen($this->reference) > 64) {
            throw EgypayException::invalidRequest('the reference must be 1 to 64 characters');
        }
        if ($this->items !== []) {
            foreach ($this->items as $item) {
                if (! $item->unitPrice->currency->equals($this->amount->currency)) {
                    throw EgypayException::invalidRequest("every item must be in the payment's currency");
                }
            }
            $total = array_sum(array_map(fn (Item $item) => $item->totalMinor(), $this->items));
            if ($total !== $this->amount->minor) {
                throw EgypayException::invalidRequest("the items add up to {$total} minor units, the amount is {$this->amount->minor}");
            }
        }
    }

    /** A random reference: `pay_` and 24 base32 characters. */
    public static function newReference(): string
    {
        $alphabet = 'abcdefghijklmnopqrstuvwxyz234567';
        $reference = 'pay_';
        for ($i = 0; $i < 24; $i++) {
            $reference .= $alphabet[random_int(0, 31)];
        }

        return $reference;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $optionalString = fn (string $key) => isset($value[$key]) ? (string) $value[$key] : null;

        return new self(
            Money::fromArray($value['amount']),
            (string) ($value['reference'] ?? ''),
            $optionalString('description'),
            Customer::fromArray((array) ($value['customer'] ?? [])),
            array_map(fn ($item) => Item::fromArray((array) $item), array_values((array) ($value['items'] ?? []))),
            array_map(fn ($method) => PaymentMethod::fromArray((array) $method), array_values((array) ($value['methods'] ?? []))),
            $optionalString('return_url'),
            $optionalString('webhook_url'),
            Language::tryFrom((string) ($value['language'] ?? 'ar')) ?? Language::Ar,
            isset($value['expires_in']) ? (int) $value['expires_in'] : null,
            (array) ($value['metadata'] ?? []),
            (array) ($value['options'] ?? []),
            $optionalString('idempotency_key'),
            $optionalString('on_behalf_of'),
        );
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'reference' => $this->reference,
            'amount' => $this->amount->toArray(),
            'description' => $this->description,
            'customer' => $this->customer->toArray(),
            'items' => array_map(fn (Item $item) => $item->toArray(), $this->items),
            'methods' => array_map(fn (PaymentMethod $method) => $method->toArray(), $this->methods),
            'return_url' => $this->returnUrl,
            'webhook_url' => $this->webhookUrl,
            'language' => $this->language->value,
            'expires_in' => $this->expiresIn,
            'metadata' => Json::map($this->metadata),
            'options' => Json::map($this->options),
            'idempotency_key' => $this->idempotencyKey,
            'on_behalf_of' => $this->onBehalfOf,
        ];
    }
}
