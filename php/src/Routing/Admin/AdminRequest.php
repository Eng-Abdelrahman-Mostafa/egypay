<?php

declare(strict_types=1);

namespace Egypay\Routing\Admin;

/** What the routing admin gate sees of a request: the method, the action, the tenant and the headers. */
final class AdminRequest
{
    /**
     * @param  string  $action  `simulate`, `validate`, `rules.list` or `rules.put`
     * @param  array<string, string>  $headers  lower-cased names
     */
    public function __construct(
        public readonly string $method,
        public readonly string $action,
        public readonly ?string $tenant,
        public readonly array $headers,
    ) {}

    /** A header's value, by case-insensitive name. */
    public function header(string $name): ?string
    {
        return $this->headers[strtolower($name)] ?? null;
    }
}
