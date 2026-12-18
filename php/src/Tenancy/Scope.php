<?php

declare(strict_types=1);

namespace Egypay\Tenancy;

use Egypay\Exceptions\EgypayException;
use Stringable;

/** Where an operation runs (R57): the current context, the central application, or a tenant. */
final class Scope implements Stringable
{
    private function __construct(public readonly string $kind, public readonly ?string $tenant = null) {}

    public static function current(): self
    {
        return new self('current');
    }

    public static function central(): self
    {
        return new self('central');
    }

    public static function tenant(string|int $id): self
    {
        return new self('tenant', (string) $id);
    }

    /** `central`, `current` (or empty), `tenant:<id>`. */
    public static function parse(string $value): self
    {
        $value = trim($value);
        if ($value === 'central') {
            return self::central();
        }
        if ($value === 'current' || $value === '') {
            return self::current();
        }
        if (str_starts_with($value, 'tenant:') && trim(substr($value, 7)) !== '') {
            return self::tenant(trim(substr($value, 7)));
        }

        throw EgypayException::config("unknown scope `{$value}` (central, current or tenant:<id>)");
    }

    public function isCurrent(): bool
    {
        return $this->kind === 'current';
    }

    /** The owner this scope resolves to now. */
    public function owner(): Owner
    {
        return match ($this->kind) {
            'central' => Owner::central(),
            'tenant' => Owner::tenant((string) $this->tenant),
            default => Owner::current(),
        };
    }

    /** The value stored in `tenant_id` columns: '' for central, the id for a tenant, null for current. */
    public function ownerKey(): ?string
    {
        return match ($this->kind) {
            'central' => '',
            'tenant' => $this->tenant,
            default => null,
        };
    }

    /**
     * Run `$callback` in this scope (entering stancl/tenancy's tenant or central context when it
     * is installed and initialised).
     *
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public function run(callable $callback): mixed
    {
        return match ($this->kind) {
            'central' => TenancyBridge::central($callback),
            'tenant' => TenancyBridge::runForTenant((string) $this->tenant, $callback),
            default => $callback(),
        };
    }

    public function __toString(): string
    {
        return match ($this->kind) {
            'tenant' => 'tenant:'.$this->tenant,
            default => $this->kind,
        };
    }
}
