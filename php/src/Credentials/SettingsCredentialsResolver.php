<?php

declare(strict_types=1);

namespace Egypay\Credentials;

use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Settings\SettingsCredentials;
use Egypay\Tenancy\Owner;

/** Credentials from a settings table ({@see SettingsCredentials}), with the config section as defaults. */
final class SettingsCredentialsResolver implements CredentialsResolver
{
    public function __construct(private readonly SettingsCredentials $settings) {}

    public function resolve(Owner $owner, string $name, EgypayConfig $base): DriverConfig
    {
        return $this->settings->read($owner, $name, $base->driver($name));
    }
}
