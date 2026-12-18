<?php

declare(strict_types=1);

namespace Egypay\Console;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Routing\Candidate;
use Egypay\Routing\CountrySignals;
use Egypay\Routing\Decision;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\RoutingJson;

/** Show which gateways the routing rules pick for a context, and why (nothing is stored). */
final class RoutingSimulateCommand extends ScopedCommand
{
    protected $signature = 'egypay:routing:simulate
        {--amount= : The amount in major units (1500.00)}
        {--currency=EGP : The amount\'s currency}
        {--country= : The customer\'s country, as an explicit signal}
        {--billing-country= : The billing country signal}
        {--ip-country= : The IP country signal}
        {--group=* : A customer group}
        {--channel= : The channel (web, mobile, …)}
        {--purpose= : The purpose (course, top_up, …)}
        {--method=* : A method kind the customer asked for}
        {--tenant= : The tenant to simulate for (default: central)}
        {--json : Print the whole decision as JSON (trace included)}';

    protected $description = 'Simulate the routing rules for a payment context';

    public function handle(): int
    {
        $text = function (string $name): ?string {
            $value = $this->option($name);

            return is_string($value) && $value !== '' ? $value : null;
        };
        $amount = Money::fromDecimal($text('amount') ?? throw EgypayException::invalidRequest('--amount is required'), strtoupper($text('currency') ?? 'EGP'));
        $context = new RoutingContext(
            $amount,
            methods: array_values(array_map('strval', (array) $this->option('method'))),
            countrySignals: new CountrySignals($text('country'), $text('billing-country'), $text('ip-country')),
            groups: array_values(array_map('strval', (array) $this->option('group'))),
            channel: $text('channel'),
            purpose: $text('purpose'),
        );
        $key = (string) $text('tenant');
        /** @var Decision $decision */
        $decision = $this->inOwner($key, fn (Payments $payments) => $payments->simulate($context));
        if ($this->option('json')) {
            $this->line((string) json_encode(RoutingJson::decision($decision), JSON_PRETTY_PRINT | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE));

            return $decision->error === null ? self::SUCCESS : self::FAILURE;
        }
        $this->line(sprintf(
            '%s: rule %s (rules %s), country %s',
            self::label($key),
            $decision->routeRule ?? '(default route)',
            substr($decision->rulesHash, 0, 12),
            $decision->country->value ?? 'unknown',
        ));
        $this->table(['Gateway', 'Role', 'Amount'], array_map(fn (Candidate $candidate) => [
            $candidate->gateway,
            $candidate->role->value,
            $candidate->amount === null ? '' : "{$candidate->amount->toDecimal()} {$candidate->amount->currency->code}",
        ], $decision->candidates));
        foreach ($decision->dropped as $dropped) {
            $this->warn("dropped {$dropped->gateway}: ".($dropped->reason ?? ''));
        }
        if ($decision->error !== null) {
            $this->error($decision->error);

            return self::FAILURE;
        }

        return self::SUCCESS;
    }
}
