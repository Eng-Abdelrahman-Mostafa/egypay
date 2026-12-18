<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Exceptions\EgypayException;
use Egypay\Payments;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\TenancyBridge;
use Illuminate\Console\Command;

/** A command that runs for the central application (default), `--tenant=ID…`, or `--all-tenants`. */
abstract class ScopedCommand extends Command
{
    protected const SCOPE_OPTIONS = '{--tenant=* : Run for these tenants}
        {--all-tenants : Run for every tenant and the central application}
        {--central : With --tenant, run for the central application too}';

    /** @return list<string> owner keys (`''` is central) */
    protected function ownerKeys(): array
    {
        if ($this->option('all-tenants')) {
            if (! TenancyBridge::available()) {
                throw EgypayException::config('--all-tenants needs stancl/tenancy');
            }
            $keys = TenancyBridge::tenantIds();
            $keys[] = '';

            return $keys;
        }
        /** @var list<string> $tenants */
        $tenants = array_values(array_filter(array_map('strval', (array) $this->option('tenant')), fn (string $id) => $id !== ''));
        if ($tenants === []) {
            return [''];
        }
        if ($this->option('central')) {
            $tenants[] = '';
        }

        return $tenants;
    }

    /**
     * Run `$work` with the payments of owner `$key`, in its scope.
     *
     * @template T
     *
     * @param  callable(Payments): T  $work
     * @return T
     */
    protected function inOwner(string $key, callable $work): mixed
    {
        $scope = Owner::fromKey($key)->scope();

        return $scope->run(fn () => $work(Payments::current()->scope($scope)));
    }

    protected static function label(string $key): string
    {
        return $key === '' ? 'central' : "tenant {$key}";
    }

    protected function minutes(string $option, int $default): int
    {
        $value = $this->option($option);

        return min(is_numeric($value) ? max(0, (int) $value) : $default, 52_560_000);
    }

    /**
     * Run `$work` for every selected owner; failures counted by `$failures` from each result.
     *
     * @param  callable(Payments): mixed  $work
     * @param  callable(string, mixed): int  $report  prints a result, returns its failures
     */
    protected function forEachOwner(callable $work, callable $report): int
    {
        $failures = 0;
        foreach ($this->ownerKeys() as $key) {
            try {
                $failures += $report($key, $this->inOwner($key, $work));
            } catch (\Throwable $error) {
                $this->error(self::label($key).": {$error->getMessage()}");
                $failures++;
            }
        }

        return $failures > 0 ? self::FAILURE : self::SUCCESS;
    }
}
