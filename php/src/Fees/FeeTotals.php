<?php

declare(strict_types=1);

namespace Egypay\Fees;

use Egypay\Money\Currency;
use Egypay\Money\Money;

/** Fee totals for one currency. */
final class FeeTotals
{
    public function __construct(
        public int $count,
        public Money $gross,
        public Money $gatewayCost,
        public Money $commission,
        public Money $net,
    ) {}

    /** Nothing counted yet. */
    public static function zero(Currency $currency): self
    {
        $zero = new Money(0, $currency);

        return new self(0, $zero, $zero, $zero, $zero);
    }

    /** These totals with one more transaction. */
    public function add(FeeBreakdown $breakdown): self
    {
        return new self(
            $this->count + 1,
            $this->gross->withMinor($this->gross->minor + $breakdown->gross->minor),
            $this->gatewayCost->withMinor($this->gatewayCost->minor + $breakdown->gatewayCost->minor),
            $this->commission->withMinor($this->commission->minor + $breakdown->commission->minor),
            $this->net->withMinor($this->net->minor + $breakdown->net->minor),
        );
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'count' => $this->count,
            'gross' => $this->gross->toArray(),
            'gateway_cost' => $this->gatewayCost->toArray(),
            'commission' => $this->commission->toArray(),
            'net' => $this->net->toArray(),
        ];
    }
}
