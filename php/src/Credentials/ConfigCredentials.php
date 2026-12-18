<?php

declare(strict_types=1);

namespace Egypay\Credentials;

use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Tenancy\Owner;

/** The application config, as is, for every owner. */
final class ConfigCredentials implements CredentialsResolver
{
    public function resolve(Owner $owner, string $name, EgypayConfig $base): DriverConfig
    {
        return $base->driver($name);
    }
}
