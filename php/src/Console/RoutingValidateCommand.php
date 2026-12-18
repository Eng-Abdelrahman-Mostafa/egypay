<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Payments;
use Egypay\Routing\Report;

/** Validate the routing rules of each scope against its live gateways. */
final class RoutingValidateCommand extends ScopedCommand
{
    protected $signature = 'egypay:routing:validate '.self::SCOPE_OPTIONS;

    protected $description = 'Validate the routing rules against the configured gateways';

    public function handle(): int
    {
        return $this->forEachOwner(
            fn (Payments $payments) => $payments->validateRoutingRules(),
            function (string $key, mixed $report): int {
                /** @var Report $report */
                $label = self::label($key);
                foreach ($report->errors as $diagnostic) {
                    $this->error("{$label}: {$diagnostic->code} ".($diagnostic->rule ?? '-').": {$diagnostic->message}");
                }
                foreach ($report->warnings as $diagnostic) {
                    $this->warn("{$label}: {$diagnostic->code} ".($diagnostic->rule ?? '-').": {$diagnostic->message}");
                }
                if (! $report->isOk()) {
                    return 1;
                }
                $this->line("{$label}: ok (".count($report->warnings).' warnings)');

                return 0;
            },
        );
    }
}
