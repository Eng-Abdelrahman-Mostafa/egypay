<?php

declare(strict_types=1);

namespace Egypay\Tenancy;

use Egypay\Exceptions\EgypayException;

/**
 * The optional bridge to stancl/tenancy, detected at run time. Without it (or when it is not
 * initialised) every operation runs in the central context.
 */
final class TenancyBridge
{
    /** Whether stancl/tenancy is installed and bound in the container. */
    public static function available(): bool
    {
        return class_exists(\Stancl\Tenancy\Tenancy::class) && function_exists('app') && app()->bound(\Stancl\Tenancy\Tenancy::class);
    }

    private static function tenancy(): ?\Stancl\Tenancy\Tenancy
    {
        if (! self::available()) {
            return null;
        }
        /** @var \Stancl\Tenancy\Tenancy $tenancy */
        $tenancy = app(\Stancl\Tenancy\Tenancy::class);

        return $tenancy;
    }

    public static function currentTenantId(): ?string
    {
        $tenancy = self::tenancy();
        if ($tenancy === null || ! $tenancy->initialized || $tenancy->tenant === null) {
            return null;
        }

        return (string) $tenancy->tenant->getTenantKey();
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

        return $tenancy->run($tenant, fn () => $callback());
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
}
