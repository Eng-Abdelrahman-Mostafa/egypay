<?php

declare(strict_types=1);

namespace Egypay\Fees;

use Egypay\Fx\BigInt;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Store\PaymentTransaction;

/**
 * Gateway-cost, commission and customer-surcharge rules. For each, the most specific matching
 * rule applies (ties: the first added). Amounts in different currencies are never added together.
 */
final class FeeSchedule
{
    /**
     * @param  list<FeeRule>  $gateway  gateway cost rules
     * @param  list<FeeRule>  $commission  commission rules
     * @param  list<FeeRule>  $surcharge  customer surcharge rules: added to what the customer pays
     */
    public function __construct(
        public array $gateway = [],
        public array $commission = [],
        public array $surcharge = [],
    ) {}

    /** An empty schedule (no fees). */
    public static function new(): self
    {
        return new self;
    }

    /** Add a gateway-cost rule. */
    public function gateway(FeeRule $rule): self
    {
        $copy = clone $this;
        $copy->gateway[] = $rule;

        return $copy;
    }

    /** Add a commission rule. */
    public function commission(FeeRule $rule): self
    {
        $copy = clone $this;
        $copy->commission[] = $rule;

        return $copy;
    }

    /** Add a customer surcharge rule. */
    public function surcharge(FeeRule $rule): self
    {
        $copy = clone $this;
        $copy->surcharge[] = $rule;

        return $copy;
    }

    /** @param  list<FeeRule>  $rules */
    private static function best(array $rules, string $provider, Currency $currency, ?string $method): ?FeeRule
    {
        $best = null;
        foreach ($rules as $rule) {
            if ($rule->matches($provider, $currency, $method) && ($best === null || $rule->specificity() > $best->specificity())) {
                $best = $rule;
            }
        }

        return $best;
    }

    /** The surcharge for paying `amount` through `provider` with `method` (zero when no rule matches). */
    public function surchargeFor(string $provider, Money $amount, ?string $method): Money
    {
        $rule = self::best($this->surcharge, $provider, $amount->currency, $method);
        if ($rule === null) {
            return new Money(0, $amount->currency);
        }
        // A surcharge isn't capped by the amount: it is added to it.
        $fee = BigInt::max($rule->uncapped((string) max($amount->minor, 0)), '0');

        return new Money(BigInt::fitsI64($fee) ? BigInt::toInt($fee) : PHP_INT_MAX, $amount->currency);
    }

    /**
     * The fees on `amount` paid through `provider` with `method`. A transaction paid from the
     * customer's balance (no gateway involved) is free of both.
     */
    public function quote(string $provider, Money $amount, ?string $method = null, bool $paidFromBalance = false): FeeBreakdown
    {
        $zero = new Money(0, $amount->currency);
        $rules = [];
        if ($paidFromBalance) {
            [$gatewayCost, $commission] = [$zero, $zero];
        } else {
            $gatewayRule = self::best($this->gateway, $provider, $amount->currency, $method);
            $commissionRule = self::best($this->commission, $provider, $amount->currency, $method);
            foreach ([$gatewayRule, $commissionRule] as $rule) {
                if ($rule !== null && $rule->name !== null) {
                    $rules[] = $rule->name;
                }
            }
            $gatewayCost = $gatewayRule?->fee($amount) ?? $zero;
            $commission = $commissionRule?->fee($amount) ?? $zero;
        }
        $net = max($amount->minor - $gatewayCost->minor - $commission->minor, 0);

        return new FeeBreakdown($amount, $gatewayCost, $commission, new Money($net, $amount->currency), $rules);
    }

    /** The fees on a stored payment: its paid amount minus refunds (nothing for an unpaid one). */
    public function quotePayment(PaymentTransaction $payment, bool $paidFromBalance = false): FeeBreakdown
    {
        $collected = $payment->status->isPaid() ? $payment->refundable() : new Money(0, $payment->amount->currency);

        return $this->quote($payment->provider, $collected, $payment->method?->kind(), $paidFromBalance);
    }

    /**
     * Totals per currency code.
     *
     * @param  iterable<FeeBreakdown>  $breakdowns
     * @return array<string, FeeTotals> ordered by currency code
     */
    public function summarize(iterable $breakdowns): array
    {
        $totals = [];
        foreach ($breakdowns as $breakdown) {
            $code = $breakdown->gross->currency->code;
            $totals[$code] = ($totals[$code] ?? FeeTotals::zero($breakdown->gross->currency))->add($breakdown);
        }
        ksort($totals);

        return $totals;
    }

    /** @param  array<string, mixed>  $value  the serde shape */
    public static function fromArray(array $value): self
    {
        $rules = fn (string $key) => array_values(array_map(fn ($rule) => FeeRule::fromArray((array) $rule), (array) ($value[$key] ?? [])));

        return new self($rules('gateway'), $rules('commission'), $rules('surcharge'));
    }

    /** @return array{gateway: list<array<string, mixed>>, commission: list<array<string, mixed>>, surcharge: list<array<string, mixed>>} */
    public function toArray(): array
    {
        $rules = fn (array $list) => array_values(array_map(fn (FeeRule $rule) => $rule->toArray(), $list));

        return ['gateway' => $rules($this->gateway), 'commission' => $rules($this->commission), 'surcharge' => $rules($this->surcharge)];
    }
}
