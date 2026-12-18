<?php

declare(strict_types=1);

namespace Egypay\Overrides;

use Egypay\Config\DriverConfig;
use Egypay\Tenancy\Owner;

/**
 * Per-owner availability and display settings applied to a resolved gateway config (enabled,
 * methods, currencies, limits, label…). Bind an implementation in the container (the settings
 * table integration does) and every driver the payments layer resolves goes through it.
 */
interface DriverOverrides
{
    public function apply(Owner $owner, DriverConfig $config): DriverConfig;
}
