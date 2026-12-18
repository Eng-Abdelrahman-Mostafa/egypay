<?php

declare(strict_types=1);

namespace Egypay\Credentials;

use Closure;
use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Tenancy\Owner;

/** A resolver from a closure `fn (Owner $owner, string $name, EgypayConfig $base): DriverConfig`. */
final class CallbackCredentials implements CredentialsResolver
{
    /** @param  Closure(Owner, string, EgypayConfig): DriverConfig  $lookup */
    public function __construct(private readonly Closure $lookup) {}

    public function resolve(Owner $owner, string $name, EgypayConfig $base): DriverConfig
    {
        return ($this->lookup)($owner, $name, $base);
    }
}
