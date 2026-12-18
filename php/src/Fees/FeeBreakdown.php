<?php

declare(strict_types=1);

namespace Egypay\Fees;

use Egypay\Money\Money;

/** The fees on one transaction. */
final class FeeBreakdown
{
    /**
     * @param  Money  $gross  what the customer paid
     * @param  Money  $gatewayCost  what the gateway keeps
     * @param  Money  $commission  your commission
     * @param  Money  $net  what is left: gross − gateway cost − commission (never below zero)
     * @param  list<string>  $rules  the names of the rules that applied (gateway cost first)
     */
    public function __construct(
        public Money $gross,
        public Money $gatewayCost,
        public Money $commission,
        public Money $net,
        public array $rules = [],
    ) {}

    /** @return array{gross: array<string, mixed>, gateway_cost: array<string, mixed>, commission: array<string, mixed>, net: array<string, mixed>, rules: list<string>} */
    public function toArray(): array
    {
        return [
            'gross' => $this->gross->toArray(),
            'gateway_cost' => $this->gatewayCost->toArray(),
            'commission' => $this->commission->toArray(),
            'net' => $this->net->toArray(),
            'rules' => $this->rules,
        ];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(
            Money::fromArray($value['gross']),
            Money::fromArray($value['gateway_cost']),
            Money::fromArray($value['commission']),
            Money::fromArray($value['net']),
            array_values(array_map('strval', (array) ($value['rules'] ?? []))),
        );
    }
}
