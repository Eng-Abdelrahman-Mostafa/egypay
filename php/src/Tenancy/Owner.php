<?php

declare(strict_types=1);

namespace Egypay\Tenancy;

use Stringable;

/** Who owns a row: the central application ('') or a tenant (its id). */
final class Owner implements Stringable
{
    private function __construct(public readonly string $key) {}

    public static function central(): self
    {
        return new self('');
    }

    public static function tenant(string|int $id): self
    {
        return new self((string) $id);
    }

    public static function fromKey(string $key): self
    {
        return new self($key);
    }

    /** The current tenant when tenancy is initialised, central otherwise. */
    public static function current(): self
    {
        $id = TenancyBridge::currentTenantId();

        return $id === null ? self::central() : new self($id);
    }

    public function isCentral(): bool
    {
        return $this->key === '';
    }

    public function tenantId(): ?string
    {
        return $this->key === '' ? null : $this->key;
    }

    public function scope(): Scope
    {
        return $this->key === '' ? Scope::central() : Scope::tenant($this->key);
    }

    public function equals(self $other): bool
    {
        return $this->key === $other->key;
    }

    public function __toString(): string
    {
        return $this->key === '' ? 'central' : 'tenant:'.$this->key;
    }
}
