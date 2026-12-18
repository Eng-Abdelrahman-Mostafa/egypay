<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use stdClass;

/** Everything a rule can test about a checkout. */
final class RoutingContext
{
    /**
     * @param  list<string>  $methods  requested method kinds (empty: any)
     * @param  list<CountrySource>|null  $countryPrecedence  null: explicit, billing, phone, IP
     * @param  list<string>  $groups  `customer.groups`
     * @param  array<string, string>  $tenant  `tenant.id`, `tenant.plan`, `tenant.type`
     * @param  array<string, string>  $metadata  `metadata.<key>` (string values only)
     */
    public function __construct(
        public Money $amount,
        public array $methods = [],
        public CountrySignals $countrySignals = new CountrySignals,
        public ?array $countryPrecedence = null,
        public ?string $customerId = null,
        public array $groups = [],
        public ?bool $returning = null,
        public ?string $scope = null,
        public array $tenant = [],
        public ?string $channel = null,
        public ?string $purpose = null,
        public ?bool $onBehalfOf = null,
        public array $metadata = [],
    ) {}

    /**
     * The context a checkout request implies: its amount, methods, customer id and country (as
     * the `explicit` signal), on-behalf-of and string metadata.
     */
    public static function fromRequest(CheckoutRequest $request): self
    {
        $context = new self($request->amount);
        $context->methods = array_map(fn (PaymentMethod $method) => $method->kind(), $request->methods);
        $customer = $request->customer;
        $context->customerId = $customer->id !== null && $customer->id !== '' ? $customer->id : null;
        if ($customer->country !== null && $customer->country !== '') {
            $context->countrySignals->explicit = $customer->country;
        }
        $context->onBehalfOf = $request->onBehalfOf === null ? null : $request->onBehalfOf !== '';
        $context->metadata = self::stringMap($request->metadata);

        return $context;
    }

    /**
     * Parse the context document (`spec/schemas/routing-context.schema.json`).
     *
     * @throws EgypayException `invalid_request` when it doesn't match the schema
     */
    public static function fromSpec(mixed $value): self
    {
        $invalid = fn (string $what) => EgypayException::invalidRequest("routing context: {$what}");
        if ($value instanceof stdClass) {
            $value = json_decode((string) json_encode($value), true);
        }
        if (! is_array($value) || ($value !== [] && array_is_list($value))) {
            throw $invalid('not an object');
        }
        if (! array_key_exists('amount', $value)) {
            throw $invalid('`amount` is required');
        }
        $amount = is_array($value['amount']) ? $value['amount'] : [];
        $minor = $amount['minor'] ?? null;
        $minor = match (true) {
            is_string($minor) => Decoder::parseInt($minor) ?? throw $invalid('bad `amount.minor`'),
            is_int($minor) => $minor,
            is_float($minor) => throw $invalid('bad `amount.minor`'),
            default => throw $invalid('`amount.minor` is required'),
        };
        if (! is_string($amount['currency'] ?? null)) {
            throw $invalid('`amount.currency` is required');
        }
        $context = new self(new Money($minor, Currency::of($amount['currency'])));
        $text = fn (mixed $item) => is_string($item) ? $item : null;
        $context->methods = self::strings($value['methods'] ?? null);
        if (array_key_exists('country_signals', $value)) {
            $signals = is_array($value['country_signals']) ? $value['country_signals'] : [];
            $context->countrySignals = new CountrySignals(
                $text($signals['explicit'] ?? null),
                $text($signals['billing'] ?? null),
                $text($signals['ip'] ?? null),
                $text($signals['phone'] ?? null),
            );
        }
        if (array_key_exists('country_precedence', $value)) {
            $precedence = [];
            foreach (self::strings($value['country_precedence']) as $name) {
                $precedence[] = CountrySource::tryFrom($name) ?? throw $invalid("unknown country signal `{$name}`");
            }
            $context->countryPrecedence = $precedence;
        }
        if (array_key_exists('customer', $value)) {
            $customer = is_array($value['customer']) ? $value['customer'] : [];
            $context->customerId = $text($customer['id'] ?? null);
            $context->groups = AttrValue::sorted(self::strings($customer['groups'] ?? null));
            $context->returning = is_bool($customer['returning'] ?? null) ? $customer['returning'] : null;
        }
        $context->scope = $text($value['scope'] ?? null);
        if (is_array($value['tenant'] ?? null)) {
            $context->tenant = self::stringMap($value['tenant']);
        }
        $context->channel = $text($value['channel'] ?? null);
        $context->purpose = $text($value['purpose'] ?? null);
        $context->onBehalfOf = is_bool($value['on_behalf_of'] ?? null) ? $value['on_behalf_of'] : null;
        if (is_array($value['metadata'] ?? null)) {
            $context->metadata = self::stringMap($value['metadata']);
        }

        return $context;
    }

    /** @return list<string> */
    private static function strings(mixed $value): array
    {
        if (! is_array($value) || ! array_is_list($value)) {
            return [];
        }

        return array_values(array_filter($value, 'is_string'));
    }

    /**
     * The string values of a map, sorted by key (others are absent to rules).
     *
     * @param  array<array-key, mixed>  $map
     * @return array<string, string>
     */
    public static function stringMap(array $map): array
    {
        $out = [];
        foreach ($map as $key => $item) {
            if (is_string($item)) {
                $out[(string) $key] = $item;
            }
        }
        ksort($out, SORT_STRING);

        return $out;
    }

    /** Add a customer group. */
    public function group(string $group): self
    {
        $this->groups = AttrValue::sorted([...$this->groups, $group]);

        return $this;
    }

    /** Set a free attribute: `tenant.*`, `metadata.<key>`, `customer.id`, `channel` or `purpose`. */
    public function attribute(string $name, string $value): self
    {
        if (str_starts_with($name, 'tenant.')) {
            $this->tenant[substr($name, 7)] = $value;
            ksort($this->tenant, SORT_STRING);
        } elseif (str_starts_with($name, 'metadata.')) {
            $this->metadata[substr($name, 9)] = $value;
            ksort($this->metadata, SORT_STRING);
        } elseif ($name === 'customer.id') {
            $this->customerId = $value;
        } elseif ($name === 'channel') {
            $this->channel = $value;
        } elseif ($name === 'purpose') {
            $this->purpose = $value;
        }

        return $this;
    }

    /** The resolved country. */
    public function resolveCountry(): CountryResolution
    {
        return Country::resolve($this->countrySignals, $this->countryPrecedence ?? Country::DEFAULT_PRECEDENCE);
    }

    /**
     * The attribute's value normalised for comparison (country and currency codes upper-cased;
     * methods, channel and purpose lower-cased; everything else exact). Null: missing.
     */
    public function value(string $attribute, CountryResolution $country): ?AttrValue
    {
        $text = fn (?string $value) => $value === null ? null : AttrValue::text($value);
        $lower = fn (?string $value) => $value === null || $value === '' ? null : AttrValue::text(strtolower(trim($value)));
        $signal = fn (string $name) => $text($country->signals[$name] ?? null);

        return match ($attribute) {
            'customer.country' => $text($country->value),
            'billing.country' => $signal('billing'),
            'ip.country' => $signal('ip'),
            'phone.country' => $signal('phone'),
            'ip.anonymous' => AttrValue::bool($country->ipAnonymous),
            'customer.id' => $text($this->customerId),
            'customer.groups' => $this->groups === [] ? null : AttrValue::set($this->groups),
            'customer.returning' => $this->returning === null ? null : AttrValue::bool($this->returning),
            'currency' => AttrValue::text($this->amount->currency->code),
            'amount' => AttrValue::money($this->amount),
            'methods' => ($methods = $this->normalizedMethods()) === [] ? null : AttrValue::set($methods),
            'scope' => $text($this->scope),
            'tenant.id', 'tenant.plan', 'tenant.type' => $text($this->tenant[substr($attribute, 7)] ?? null),
            'channel' => $lower($this->channel),
            'purpose' => $lower($this->purpose),
            'on_behalf_of' => $this->onBehalfOf === null ? null : AttrValue::bool($this->onBehalfOf),
            default => str_starts_with($attribute, 'metadata.') ? $text($this->metadata[substr($attribute, 9)] ?? null) : null,
        };
    }

    /**
     * The requested methods trimmed, lower-cased, without empty ones.
     *
     * @return list<string>
     */
    public function normalizedMethods(): array
    {
        $out = [];
        foreach ($this->methods as $method) {
            $method = strtolower(trim($method));
            if ($method !== '') {
                $out[] = $method;
            }
        }

        return $out;
    }

    /**
     * The context as stored on an intent: the customer id, metadata and raw signals are dropped.
     */
    public function redacted(): stdClass
    {
        $country = $this->resolveCountry();
        $out = [
            'amount' => $this->amount->toArray(),
            'currency' => $this->amount->currency->code,
        ];
        if ($country->value !== null) {
            $out['customer.country'] = $country->value;
        }
        if ($this->methods !== []) {
            $out['methods'] = $this->methods;
        }
        if ($this->groups !== []) {
            $out['customer.groups'] = $this->groups;
        }
        foreach (['channel' => $this->channel, 'purpose' => $this->purpose] as $key => $value) {
            if ($value !== null) {
                $out[$key] = $value;
            }
        }
        foreach ($this->tenant as $key => $value) {
            $out["tenant.{$key}"] = $value;
        }
        ksort($out, SORT_STRING);

        return (object) $out;
    }
}
