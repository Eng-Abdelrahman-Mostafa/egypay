<?php

declare(strict_types=1);

namespace Egypay\Facades;

use Illuminate\Support\Facades\Facade;

/**
 * @method static \Egypay\Driver driver(string $name)
 * @method static \Egypay\Driver driverFor(\Egypay\Tenancy\Owner $owner, string $name)
 * @method static \Egypay\Driver defaultDriver()
 * @method static \Egypay\Payments payments(?\Egypay\Tenancy\Scope $scope = null)
 * @method static \Egypay\Gateway\Gateway fake(string $name, ?\Egypay\Gateway\Gateway $fake = null)
 * @method static \Egypay\Egypay extend(string $name, \Egypay\Gateway\Gateway|\Closure $gateway)
 * @method static \Egypay\Egypay resolveCredentialsWith(\Egypay\Credentials\CredentialsResolver|\Closure $resolver)
 * @method static \Egypay\Config\EgypayConfig config()
 * @method static list<string> names()
 *
 * @see \Egypay\Egypay
 */
final class Egypay extends Facade
{
    protected static function getFacadeAccessor(): string
    {
        return \Egypay\Egypay::class;
    }
}
