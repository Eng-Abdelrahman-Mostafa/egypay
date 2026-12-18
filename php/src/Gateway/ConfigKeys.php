<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Config\DriverConfig;

/** The credential and option keys a driver reads (`EGYPAY_<GATEWAY>_<KEY>`). */
final class ConfigKeys
{
    /**
     * @param  list<string>  $secrets
     * @param  list<string>  $options
     * @param  list<string>  $required
     */
    public function __construct(public array $secrets = [], public array $options = [], public array $required = []) {}

    /** @return list<string> the required keys missing from `$config` */
    public function missing(DriverConfig $config): array
    {
        return array_values(array_filter($this->required, fn (string $key) => in_array($key, $this->secrets, true)
            ? ! $config->hasSecret($key)
            : $config->get($key) === null));
    }

    /** @return array<string, list<string>> */
    public function toArray(): array
    {
        return ['secrets' => $this->secrets, 'options' => $this->options, 'required' => $this->required];
    }
}
