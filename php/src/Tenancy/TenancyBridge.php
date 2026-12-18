<?php

declare(strict_types=1);

namespace Egypay\Tenancy;

use Egypay\Exceptions\EgypayException;
use Illuminate\Database\Eloquent\Model;
use Stancl\Tenancy\Contracts\Tenant as TenantContract;
use Stancl\Tenancy\Tenancy;

/**
 * The optional bridge to stancl/tenancy, detected at run time. Without it (or when it is not
 * initialised) every operation runs in the central context.
 */
final class TenancyBridge
{
    /** Whether stancl/tenancy is installed and bound in the container. */
    public static function available(): bool
    {
        return class_exists(Tenancy::class) && function_exists('app') && app()->bound(Tenancy::class);
    }

    private static function tenancy(): ?Tenancy
    {
        if (! self::available()) {
            return null;
        }
        /** @var Tenancy $tenancy */
        $tenancy = app(Tenancy::class);

        return $tenancy;
    }

    public static function currentTenantId(): ?string
    {
        $tenancy = self::tenancy();
        if ($tenancy === null || ! $tenancy->initialized) {
            return null;
        }

        return self::keyOf($tenancy->tenant);
    }

    /** A tenant's key, or null for anything that is not a tenant. */
    private static function keyOf(mixed $tenant): ?string
    {
        return $tenant instanceof TenantContract ? (string) $tenant->getTenantKey() : null;
    }

    /**
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public static function central(callable $callback): mixed
    {
        $tenancy = self::tenancy();
        if ($tenancy === null || ! $tenancy->initialized) {
            return $callback();
        }

        return $tenancy->central(fn () => $callback());
    }

    /**
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public static function runForTenant(string $id, callable $callback): mixed
    {
        if (self::currentTenantId() === $id) {
            return $callback();
        }
        $tenancy = self::tenancy();
        if ($tenancy === null) {
            return $callback();
        }
        $tenant = $tenancy->find($id);
        if ($tenant === null) {
            throw EgypayException::notFound("tenant `{$id}`");
        }

        return $tenant->run(fn () => $callback());
    }

    /** `not_found` unless the tenant exists (when tenancy is installed). */
    public static function ensureTenant(string $id): void
    {
        if (self::currentTenantId() === $id) {
            return;
        }
        $tenancy = self::tenancy();
        if ($tenancy !== null && $tenancy->find($id) === null) {
            throw EgypayException::notFound("tenant `{$id}`");
        }
    }

    /**
     * A value of tenant `$id`'s data (stancl/tenancy's data column), or null without tenancy.
     * `not_found` when tenancy is installed and the tenant doesn't exist.
     */
    public static function tenantData(string $id, string $key): mixed
    {
        $tenancy = self::tenancy();
        if ($tenancy === null) {
            return null;
        }
        $tenant = $tenancy->initialized && self::keyOf($tenancy->tenant) === $id
            ? $tenancy->tenant
            : $tenancy->find($id);
        if ($tenant === null) {
            throw EgypayException::notFound("tenant `{$id}`");
        }
        $value = $tenant instanceof Model ? $tenant->getAttribute($key) : ($tenant->{$key} ?? null);

        return $value instanceof \ArrayObject ? $value->getArrayCopy() : $value;
    }

    /** @return list<string> every tenant's id (none without tenancy), for commands that run per tenant */
    public static function tenantIds(): array
    {
        if (! self::available() || ! function_exists('tenancy')) {
            return [];
        }
        $model = config('tenancy.tenant_model');
        if (! is_string($model) || ! class_exists($model)) {
            return [];
        }

        $instance = new $model;
        if (! $instance instanceof Model || ! $instance instanceof TenantContract) {
            return [];
        }

        return array_values(array_map('strval', $instance->newQuery()->pluck($instance->getTenantKeyName())->all()));
    }
}
