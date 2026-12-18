<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;
use Illuminate\Console\Command;
use Throwable;

/** The gateways, their mode, whether they're configured, and what they can do. */
final class ListDriversCommand extends Command
{
    protected $signature = 'egypay:drivers';

    protected $description = 'List the payment gateways and their configuration';

    public function handle(): int
    {
        $payments = Payments::current();
        $owner = $payments->owner();
        $egypay = $payments->egypay();
        $names = array_unique([...array_keys($egypay->config()->drivers), ...$egypay->names()]);
        sort($names);
        $rows = [];
        foreach ($names as $name) {
            try {
                $driver = $payments->driverFor($owner, $name);
                $capabilities = $driver->capabilities();
                $missing = $driver->gateway()->configKeys()->missing($driver->config());
            } catch (Throwable) {
                continue;
            }
            $configured = $missing === [] ? 'yes' : 'no (missing '.implode(', ', $missing).')';
            if (! $driver->config()->isEnabled()) {
                $configured .= ', disabled';
            }
            $rows[] = [
                $name,
                $driver->config()->driver,
                $driver->config()->mode->value,
                $configured,
                implode(', ', array_map(fn ($operation) => $operation->value, $capabilities->operations)),
                implode(', ', $capabilities->methods),
                $capabilities->signatureCoversOutcome ? 'signature' : 'inquiry',
            ];
        }
        $this->table(['Name', 'Driver', 'Mode', 'Configured', 'Operations', 'Methods', 'Webhook proof'], $rows);
        $this->info("default driver: {$egypay->config()->default}");

        return self::SUCCESS;
    }
}
