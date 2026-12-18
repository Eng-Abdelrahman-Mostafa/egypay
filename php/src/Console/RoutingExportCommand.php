<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;
use Egypay\Routing\RuleSet;

/** Print the rule set that routes exactly as the current route does (a starting point for rules). */
final class RoutingExportCommand extends ScopedCommand
{
    protected $signature = 'egypay:routing:export
        {--tenant= : The tenant whose route to export (default: central)}';

    protected $description = 'Export the current route as routing rules';

    public function handle(): int
    {
        $tenant = $this->option('tenant');
        /** @var RuleSet $rules */
        $rules = $this->inOwner(is_string($tenant) ? $tenant : '', fn (Payments $payments) => $payments->exportRoutingRules());
        $this->line((string) json_encode($rules->toValue(), JSON_PRETTY_PRINT | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE));

        return self::SUCCESS;
    }
}
