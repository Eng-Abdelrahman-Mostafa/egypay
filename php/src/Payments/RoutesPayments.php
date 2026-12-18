<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Fx\Fx;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Routing\DatabaseRules;
use Egypay\Routing\Decision;
use Egypay\Routing\GatewayOption;
use Egypay\Routing\MergedRules;
use Egypay\Routing\Picker;
use Egypay\Routing\Report;
use Egypay\Routing\Route;
use Egypay\Routing\RouteEntry;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\Rule;
use Egypay\Routing\RulePatch;
use Egypay\Routing\RuleSet;
use Egypay\Routing\Selection;
use Egypay\Settings\EgypaySettings;
use Egypay\Settings\SettingsProviders;
use Egypay\Store\PaymentIntent;
use Egypay\Store\PaymentRefund;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Store;
use Egypay\Tenancy\Owner;

/**
 * Intents, routed checkout, the picker and routing rules on {@see Payments}.
 *
 * Three ways to collect an intent: {@see checkoutRouted()} tries the route's gateways in order,
 * failing over only when the provider certainly holds nothing; {@see createIntent()}, then
 * {@see options()} for a picker and {@see execute()} for the customer's choice; or the same calls
 * from a payment page. With routing rules the stored decision of each intent drives all three.
 */
trait RoutesPayments
{
    /**
     * Create an intent for `$request` (its amount, customer, items, description, metadata and
     * options become every attempt's). The same idempotency key returns the same intent; a
     * different amount or currency for it is `idempotency_conflict`.
     */
    public function createIntent(CheckoutRequest $request): PaymentIntent
    {
        return (new IntentRouting($this))->open($this->owner(), $request);
    }

    /** An intent of this scope by reference. */
    public function intent(string $reference): ?PaymentIntent
    {
        return (new IntentRouting($this))->find($reference);
    }

    /**
     * The attempts of an intent, oldest first.
     *
     * @return list<PaymentTransaction>
     */
    public function attempts(string $intentReference): array
    {
        return (new IntentRouting($this))->attempts($intentReference);
    }

    /** Cancel an open intent (attempts already started still settle; a late one is flagged for review). */
    public function cancelIntent(string $intentReference): PaymentIntent
    {
        return (new IntentRouting($this))->cancel($intentReference);
    }

    /**
     * Collect `$request` through `$route` (default: the owner's `route` setting, else
     * `EGYPAY_ROUTE`, else the default gateway), or through the scope's routing rules when it has
     * any and no route is given. A repeated idempotency key returns the open attempt.
     */
    public function checkoutRouted(CheckoutRequest $request, ?Route $route = null): StartedPayment
    {
        return (new IntentRouting($this))->checkoutRouted($request, $route);
    }

    /** A routed checkout with an explicit routing context (country signals, groups, channel…). */
    public function checkoutRoutedWith(CheckoutRequest $request, RoutingContext $context): StartedPayment
    {
        return (new IntentRouting($this))->checkoutRouted($request, null, $context);
    }

    /**
     * Every gateway × method that could take the intent now, for a picker.
     *
     * @return list<GatewayOption>
     */
    public function options(string $intentReference): array
    {
        return (new IntentRouting($this))->options($intentReference);
    }

    /** Run the customer's choice for an intent (no failover: the customer chose the gateway). */
    public function execute(string $intentReference, Selection $selection): StartedPayment
    {
        return (new IntentRouting($this))->execute($intentReference, $selection);
    }

    /** The merged routing rules of this scope (legacy when there are none anywhere). */
    public function routingRules(): MergedRules
    {
        return (new RulesRouting($this))->rules($this->owner());
    }

    /** The routing decision of an intent with today's facts, null when the scope has no rules. */
    public function decision(string $intentReference): ?Decision
    {
        return (new RulesRouting($this))->decision((new IntentRouting($this))->findOrFail($intentReference));
    }

    /** Take an intent's decision again with the current rules (refused while an attempt is in doubt). */
    public function refreshDecision(string $intentReference, ?RoutingContext $context = null): ?Decision
    {
        return (new RulesRouting($this))->refresh((new IntentRouting($this))->findOrFail($intentReference), $context);
    }

    /** Evaluate the scope's rules for `$context` without storing anything (a dry run). */
    public function simulate(RoutingContext $context): Decision
    {
        return (new RulesRouting($this))->simulate($context);
    }

    /** Validate the scope's merged rules against its live gateways (and what merging ignored). */
    public function validateRoutingRules(): Report
    {
        return (new RulesRouting($this))->validate($this->owner());
    }

    /** Validate a rule-set document against the scope's live gateways. */
    public function validateRuleSet(mixed $document): Report
    {
        return (new RulesRouting($this))->validateDocument($this->owner(), $document);
    }

    /** Validate one rule and store it in the rules table when it has no errors; the report either way. */
    public function putRoutingRule(Rule|RulePatch $entry, ?int $position = null, ?string $updatedBy = null): Report
    {
        $report = $this->validateRuleSet((object) ['version' => '1', 'rules' => [$entry->toValue()]]);
        if ($report->isOk()) {
            $owner = $this->owner();
            $this->inStorage($owner, fn () => DatabaseRules::put($owner, $entry, $position, $updatedBy));
        }

        return $report;
    }

    /** Delete a rule of this scope from the rules table; whether one was deleted. */
    public function deleteRoutingRule(string $id): bool
    {
        $owner = $this->owner();

        return $this->inStorage($owner, fn () => DatabaseRules::delete($owner, $id));
    }

    /** The rules that route exactly like this scope without rules: its route, then the picker. */
    public function exportRoutingRules(): RuleSet
    {
        $rule = Rule::route('current-route');
        $rule->description = 'The route before rules (exported)';
        foreach ((new RulesRouting($this))->facts($this->owner())->settingsRoute as $gateway) {
            $rule->then->gateways[] = new RouteEntry($gateway);
        }
        $rule->then->picker = Picker::ListedThenConfigured;
        $set = new RuleSet([$rule]);
        $set->checkShape();

        return $set;
    }

    /**
     * Refund an amount in the intent's (base) currency from a payment collected in another one:
     * the presentment amount is the proportional share (exact, half-up), so the refunds add up
     * to what was paid. A payment in its intent's currency is refunded as is.
     */
    public function refundInBase(string $reference, Money $baseAmount, RefundRequest $request): PaymentRefund
    {
        $payment = $this->findOrFail($reference);
        $baseTotal = $payment->baseAmount;
        if ($baseTotal === null) {
            $request->amount = $baseAmount;

            return $this->refund($reference, $request);
        }
        $owner = $payment->owner();
        $baseBefore = 0;
        $presentmentBefore = 0;
        foreach ($this->inStorage($owner, fn () => Store::refunds($payment->id)) as $refund) {
            if ($refund->status !== 'failed' && $refund->refundReference !== $request->refundReference) {
                $baseBefore += $refund->baseAmountMinor ?? 0;
                $presentmentBefore += $refund->amountMinor;
            }
        }
        $request->amount = Fx::refundShare(
            $baseTotal,
            $payment->amount,
            $baseAmount,
            new Money($baseBefore, $baseTotal->currency),
            new Money($presentmentBefore, $payment->amount->currency),
        );
        $refund = $this->refund($reference, $request);
        $this->inStorage($owner, fn () => Store::table(Store::REFUNDS)->where('id', $refund->id)
            ->whereNull('base_amount_minor')->update(['base_amount_minor' => $baseAmount->minor]));
        $refund->baseAmountMinor ??= $baseAmount->minor;

        return $refund;
    }

    /** The owner's egypay settings, when the application bound {@see SettingsProviders}. */
    public function settings(Owner $owner): ?EgypaySettings
    {
        if (! app()->bound(SettingsProviders::class)) {
            return null;
        }
        /** @var SettingsProviders $providers */
        $providers = app(SettingsProviders::class);
        if ($providers->isEmpty()) {
            return null;
        }

        return EgypaySettings::resolve($owner, $this->egypay()->config(), $providers);
    }
}
