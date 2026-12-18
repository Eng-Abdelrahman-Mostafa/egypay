<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Driver;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;

/** Whether a gateway can take a payment now: enabled, configured, offering the method, currency and amount. */
final class Availability
{
    /**
     * `unavailable` (or `not_configured`) with the reason when it can't.
     *
     * @param  list<string>  $methods  method kinds
     * @param  bool  $checkLimits  whether the gateway's own `min_minor`/`max_minor` apply
     */
    public static function check(Driver $driver, Money $amount, array $methods, bool $checkLimits = true): void
    {
        $config = $driver->config();
        $unavailable = fn (string $reason) => EgypayException::unavailable($config->name, $reason);
        if (! $config->isEnabled()) {
            throw $unavailable('disabled');
        }
        $missing = $driver->gateway()->configKeys()->missing($config);
        if ($missing !== []) {
            throw EgypayException::notConfigured($config->name, implode(', ', $missing));
        }
        $capabilities = $driver->capabilities();
        $offered = $capabilities->methods;
        $allowed = $config->methods();
        foreach ($methods as $method) {
            if ($method === 'other') {
                continue;
            }
            if ($offered !== [] && ! in_array($method, $offered, true)) {
                throw $unavailable("does not offer {$method}");
            }
            if ($allowed !== [] && ! in_array($method, $allowed, true)) {
                throw $unavailable("{$method} is not enabled");
            }
        }
        $code = $amount->currency->code;
        $currencies = $config->currencies();
        if ($currencies !== [] && ! in_array($code, $currencies, true)) {
            throw $unavailable("does not take {$code}");
        }
        $facts = $capabilities->currencies;
        if ($facts->currencies !== null && ! in_array($code, $facts->currencies, true)) {
            throw $unavailable("does not take {$code}");
        }
        $min = $facts->minimums[$code] ?? null;
        if ($min !== null && $amount->minor < $min) {
            throw $unavailable("below the provider's minimum of ".(new Money($min, $amount->currency))->toDecimal());
        }
        if (! $checkLimits) {
            return;
        }
        $min = $config->minMinor();
        if ($min !== null && $amount->minor < $min) {
            throw $unavailable('below the minimum of '.(new Money($min, $amount->currency))->toDecimal());
        }
        $max = $config->maxMinor();
        if ($max !== null && $amount->minor > $max) {
            throw $unavailable('above the maximum of '.(new Money($max, $amount->currency))->toDecimal());
        }
    }
}
