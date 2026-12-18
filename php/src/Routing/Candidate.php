<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Money;

/** A gateway of a decision: usable (`available`) or dropped with a reason. */
final class Candidate
{
    /**
     * @param  list<string>  $methods  method kinds offered through it (empty: the gateway's own, unknown here)
     * @param  string|null  $reason  why not: `denied_by:<rule>`, `not_in_allow_only`, `not_configured`,
     *                               `disabled`, `circuit_open`, `currency_unsupported:<CUR>`, `method_unavailable`,
     *                               `below_minimum`, `above_maximum`, `rate_not_found`, `amount_too_small`
     */
    public function __construct(
        public string $gateway,
        public Role $role,
        public string $currency,
        public array $methods = [],
        public ?Money $amount = null,
        public ?FxRate $rate = null,
        public ?string $quote = null,
        public ?string $label = null,
        public bool $available = false,
        public ?string $reason = null,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        $out = [
            'gateway' => $this->gateway,
            'role' => $this->role->value,
            'methods' => $this->methods,
            'currency' => $this->currency,
        ];
        if ($this->amount !== null) {
            $out['amount'] = $this->amount->toArray();
        }
        if ($this->rate !== null) {
            $out['rate'] = $this->rate->toArray();
        }
        if ($this->quote !== null) {
            $out['quote'] = $this->quote;
        }
        if ($this->label !== null) {
            $out['label'] = $this->label;
        }
        $out['available'] = $this->available;
        if ($this->reason !== null) {
            $out['reason'] = $this->reason;
        }

        return $out;
    }
}
