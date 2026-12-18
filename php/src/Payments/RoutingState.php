<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Routing\Candidate;
use Egypay\Routing\Decision;
use Egypay\Routing\Plan;
use Egypay\Store\PaymentIntent;

/** The routing of an intent, ready to use: its stored plan, today's decision and its locked rates. */
final class RoutingState
{
    /** @param  array<string, array{0: int, 1: string}>  $quotes  quote id and reference by presentment currency */
    public function __construct(
        public readonly Plan $plan,
        public readonly Decision $decision,
        public readonly array $quotes = [],
    ) {}

    /**
     * The routing columns of an attempt through `$candidate`: the base amount and the quote when
     * it presents in another currency, and the route rule.
     *
     * @return array{base_amount_minor: ?int, base_currency: ?string, fx_quote_id: ?int, routing_rule: ?string}
     */
    public function columns(PaymentIntent $intent, Candidate $candidate): array
    {
        $converted = RulesRouting::converted($intent, $candidate);

        return [
            'base_amount_minor' => $converted ? $intent->amount->minor : null,
            'base_currency' => $converted ? $intent->amount->currency->code : null,
            'fx_quote_id' => $converted ? ($this->quotes[$candidate->currency][0] ?? null) : null,
            'routing_rule' => $this->decision->routeRule,
        ];
    }
}
