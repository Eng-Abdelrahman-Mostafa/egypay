<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Tenancy\Owner;

/**
 * A source of per-owner setting values: which values of settings group `group` are stored for
 * this owner? Implement it for a database table, the environment, a remote config service.
 */
interface SettingsProvider
{
    /**
     * The values of `group` stored for `owner`, by setting name; settings it has nothing for are
     * left out. A source error is thrown, never replaced by a default.
     *
     * @return array<string, SettingValue>
     */
    public function load(Owner $owner, string $group): array;

    /** A short name for logs. */
    public function name(): string;
}
