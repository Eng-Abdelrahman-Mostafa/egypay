<?php

declare(strict_types=1);

namespace Egypay\Credentials;

use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Tenancy\Owner;

/**
 * Resolves a gateway's config for an owner. A resolver must never hand one owner another owner's
 * secrets unless explicitly configured to: the secret also verifies webhooks.
 */
interface CredentialsResolver
{
    public function resolve(Owner $owner, string $name, EgypayConfig $base): DriverConfig;
}
