<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Exceptions\EgypayException;
use Egypay\Fx\Rate;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Routing\Candidate;
use Egypay\Routing\Decision;
use Egypay\Routing\Evaluator;
use Egypay\Routing\FxFacts;
use Egypay\Routing\FxRate;
use Egypay\Routing\GatewayFact;
use Egypay\Routing\GatewayFacts;
use Egypay\Routing\GatewayOption;
use Egypay\Routing\MergedRules;
use Egypay\Routing\MergeResult;
use Egypay\Routing\Plan;
use Egypay\Routing\Report;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\SurchargeSpec;
use Egypay\Routing\Validator;
use Egypay\Store\Intents;
use Egypay\Store\PaymentIntent;
use Egypay\Store\Row;
use Egypay\Store\Store;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Log;

/**
 * Routing with rules: the plan taken once for an intent and stored on it (which rules matched,
 * the route, the constraints, the resolved country), the facts of the moment applied each time,
 * and the exchange rates locked per intent and currency for `EGYPAY_FX_QUOTE_TTL` seconds. With
 * no rules anywhere every method answers null and routing is the 0.2 one.
 */
final class RulesRouting
{
    public function __construct(private readonly Payments $payments) {}

    /** The merged rules of `$owner` and what merging noticed (logged). */
    public function merge(Owner $owner): MergeResult
    {
        $result = $this->payments->egypay()->rulesSources()->merge($owner);
        foreach ($result->diagnostics as $diagnostic) {
            Log::warning("egypay routing rules: {$diagnostic->message}", ['code' => $diagnostic->code, 'rule' => $diagnostic->rule]);
        }

        return $result;
    }

    /** The merged routing rules of `$owner`. */
    public function rules(Owner $owner): MergedRules
    {
        return $this->merge($owner)->rules;
    }

    /** What every gateway of `$owner` can do now. */
    public function facts(Owner $owner): GatewayFacts
    {
        $config = $this->payments->egypay()->config();
        $settings = $this->payments->settings($owner);
        $route = match (true) {
            $settings !== null => $settings->route()->gateways(),
            $config->route === [] => [$config->default],
            default => $config->route,
        };
        $names = $route;
        foreach (IntentRouting::configuredNames($this->payments) as $name) {
            if (! in_array($name, $names, true)) {
                $names[] = $name;
            }
        }
        $gateways = [];
        foreach ($names as $name) {
            try {
                $driver = $this->payments->driverFor($owner, $name);
            } catch (EgypayException) {
                continue;
            }
            $driverConfig = $driver->config();
            $configured = $driver->gateway()->configKeys()->missing($driverConfig) === [];
            $gateways[$name] = GatewayFact::fromDriver($driverConfig, $driver->capabilities(), $configured, ! $driver->circuitClosed());
        }

        return new GatewayFacts($gateways, [], new FxFacts($config->fxRounding, $config->fxMarkupBps), $route);
    }

    /**
     * The routing of an open intent: its stored plan (taken now when it has none and the scope has
     * rules), with today's facts and the rates locked for it. Null: no rules, 0.2 routing.
     *
     * @param  list<string>  $methods  method kinds asked for (empty: the context's)
     */
    public function routingFor(Owner $owner, PaymentIntent $intent, ?RoutingContext $context = null, array $methods = []): ?RoutingState
    {
        $template = IntentRouting::template($intent);
        if ($intent->routingDecision !== null) {
            $plan = Plan::fromJson($intent->routingDecision);
            $context ??= RoutingContext::fromRequest($template);
            $context->amount = $intent->amount;
        } else {
            $rules = $this->rules($owner);
            if ($rules->isLegacy()) {
                return null;
            }
            $context ??= RoutingContext::fromRequest($template);
            $context->amount = $intent->amount;
            $context->scope ??= $owner->isCentral() ? 'central' : 'tenant';
            $plan = $this->storePlan($owner, $intent, Evaluator::plan($rules, $context, Carbon::now()));
        }
        if ($plan->legacy) {
            return null;
        }
        if ($methods !== []) {
            $context->methods = $methods;
        }
        $facts = $this->facts($owner);
        $quotes = $this->lockRates($owner, $intent, $plan, $facts);
        $decision = Evaluator::refilter($plan, $context, $facts);
        foreach ([...$decision->candidates, ...$decision->dropped] as $candidate) {
            if ($candidate->rate !== null && isset($quotes[$candidate->currency])) {
                $candidate->quote = $quotes[$candidate->currency][1];
            }
        }

        return new RoutingState($plan, $decision, $quotes);
    }

    /** Store `$plan` on the intent unless another request stored one first (that one wins). */
    private function storePlan(Owner $owner, PaymentIntent $intent, Plan $plan): Plan
    {
        $stored = $this->payments->inStorage($owner, function () use ($intent, $plan): ?PaymentIntent {
            Store::table(Store::INTENTS)->where('id', $intent->id)->whereNull('routing_decision')->update([
                'routing_decision' => $plan->toJson(),
                'rules_hash' => $plan->rulesHash,
                'country' => $plan->country->value,
                'context' => Json::encode($plan->context),
                'updated_at' => Store::now(),
            ]);

            return Intents::findId($intent->id);
        });

        return $stored?->routingDecision !== null ? Plan::fromJson($stored->routingDecision) : $plan;
    }

    /**
     * Lock (or reuse) a rate from the intent's currency to every currency the plan may present
     * in, and add them to `$facts`.
     *
     * @return array<string, array{0: int, 1: string}> quote id and reference by currency
     */
    private function lockRates(Owner $owner, PaymentIntent $intent, Plan $plan, GatewayFacts $facts): array
    {
        $base = $intent->amount->currency;
        $wanted = $this->wantedCurrencies($plan, $facts, $base);
        if ($wanted === []) {
            return [];
        }
        $egypay = $this->payments->egypay();
        $config = $egypay->config();
        $rates = $egypay->rates();
        $today = Carbon::now()->format('Y-m-d');
        $out = [];
        foreach ($wanted as $code) {
            try {
                $to = Currency::of($code);
            } catch (\Throwable) {
                continue;
            }
            $query = fn () => Store::table(Intents::QUOTES)->where('tenant_id', $owner->key)
                ->where('intent_id', $intent->id)->where('presentment_currency', $code);
            $latest = $this->payments->inStorage($owner, fn () => $query()->orderByDesc('generation')->first());
            $latest = $latest === null ? null : Row::of($latest);
            if ($latest !== null && Row::time($latest, 'expires_at')?->greaterThan(Carbon::now()) === true) {
                $facts->rates[] = self::quoteRate($latest);
                $out[$code] = [Row::int($latest, 'id'), Row::str($latest, 'reference')];

                continue;
            }
            $rate = $rates->rate($base, $to, $today);
            if ($rate === null) {
                continue;
            }
            $generation = $latest === null ? 1 : Row::int($latest, 'generation') + 1;
            $now = Carbon::now();
            $values = [
                'tenant_id' => $owner->key,
                'reference' => 'fxq_'.substr(CheckoutRequest::newReference(), 4),
                'intent_id' => $intent->id,
                'generation' => $generation,
                'base_minor' => $intent->amount->minor,
                'base_currency' => $base->code,
                'presentment_currency' => $code,
                'rate' => $rate->rate,
                'per' => $rate->per,
                'rate_date' => $rate->on,
                'rate_provider' => $rate->provider,
                'rounding' => $config->fxRounding,
                'markup_bps' => $plan->markupBps ?? $config->fxMarkupBps,
                'expires_at' => Store::time($now->copy()->addSeconds(max(60, $config->fxQuoteTtl))),
                'created_at' => Store::time($now),
                'updated_at' => Store::time($now),
            ];
            // A concurrent request may insert the same generation first: its quote wins.
            $quote = $this->payments->inStorage($owner, function () use ($query, $values, $generation): ?object {
                Store::table(Intents::QUOTES)->insertOrIgnore($values);

                return $query()->where('generation', $generation)->first();
            });
            if ($quote !== null) {
                $quote = Row::of($quote);
                $facts->rates[] = self::quoteRate($quote);
                $out[$code] = [Row::int($quote, 'id'), Row::str($quote, 'reference')];
            }
        }

        return $out;
    }

    /**
     * The currencies other than `$base` the plan may present in: those it names and the local
     * currency of the resolved country.
     *
     * @return list<string>
     */
    private function wantedCurrencies(Plan $plan, GatewayFacts $facts, Currency $base): array
    {
        $wanted = $plan->fixedCurrencies();
        $local = $plan->country->value === null ? null : $facts->localCurrency($plan->country->value);
        if ($local !== null && ! in_array($local, $wanted, true)) {
            $wanted[] = $local;
        }
        sort($wanted, SORT_STRING);

        return array_values(array_filter($wanted, fn (string $code) => $code !== $base->code));
    }

    /** @param  array<string, mixed>  $row */
    private static function quoteRate(array $row): FxRate
    {
        return new FxRate(
            Currency::of(Row::str($row, 'base_currency')),
            Currency::of(Row::str($row, 'presentment_currency')),
            Row::str($row, 'rate'),
            Row::str($row, 'per'),
            Row::optStr($row, 'rate_date'),
            Row::str($row, 'rate_provider'),
        );
    }

    private static function factRate(Rate $rate): FxRate
    {
        return new FxRate($rate->from, $rate->to, $rate->rate, $rate->per, $rate->on, $rate->provider);
    }

    /** The decision of an intent with today's facts, null when the scope has no rules. */
    public function decision(PaymentIntent $intent): ?Decision
    {
        return $this->routingFor($this->payments->owner(), $intent)?->decision;
    }

    /** Take the intent's decision again with the current rules (refused while an attempt is in doubt). */
    public function refresh(PaymentIntent $intent, ?RoutingContext $context = null): ?Decision
    {
        IntentRouting::requireOpen($intent);
        $owner = $this->payments->owner();
        // An attempt without a page (being created, or timed out) blocks any change.
        (new IntentRouting($this->payments))->reusable($owner, $intent, '', null);
        $this->payments->inStorage($owner, fn () => Intents::update($intent->id, ['routing_decision' => null, 'rules_hash' => null]));
        $fresh = $this->payments->inStorage($owner, fn () => Intents::findId($intent->id)) ?? $intent;

        return $this->routingFor($owner, $fresh, $context)?->decision;
    }

    /** Evaluate the scope's rules for `$context` without storing anything (rates unlocked). */
    public function simulate(RoutingContext $context): Decision
    {
        $owner = $this->payments->owner();
        $rules = $this->rules($owner);
        $context = clone $context;
        $context->scope ??= $owner->isCentral() ? 'central' : 'tenant';
        $plan = Evaluator::plan($rules, $context, Carbon::now(), true);
        $facts = $this->facts($owner);
        $rates = $this->payments->egypay()->rates();
        $today = Carbon::now()->format('Y-m-d');
        foreach ($this->wantedCurrencies($plan, $facts, $context->amount->currency) as $code) {
            $rate = $rates->rate($context->amount->currency, Currency::of($code), $today);
            if ($rate !== null) {
                $facts->rates[] = self::factRate($rate);
            }
        }

        return Evaluator::refilter($plan, $context, $facts);
    }

    /** Validate the owner's merged rules against its live gateways (with what merging ignored). */
    public function validate(Owner $owner): Report
    {
        $merged = $this->merge($owner);
        $report = Validator::validate($merged->rules, $this->facts($owner), $this->payments->egypay()->rates()->isAvailable());
        array_push($report->warnings, ...$merged->diagnostics);

        return $report;
    }

    /** Validate a rule set document against the owner's live gateways. */
    public function validateDocument(Owner $owner, mixed $document): Report
    {
        return Validator::validateJson($document, $this->facts($owner), $this->payments->egypay()->rates()->isAvailable());
    }

    /** The rules path of a routed checkout; null when the scope has no rules. */
    public function checkout(Owner $owner, PaymentIntent $intent, CheckoutRequest $request, ?RoutingContext $context): ?StartedPayment
    {
        $methods = array_map(fn ($method) => $method->kind(), $request->methods);
        $routing = $this->routingFor($owner, $intent, $context, $methods);
        if ($routing === null) {
            return null;
        }
        $template = IntentRouting::template($intent);
        $template->methods = $request->methods;
        $intents = new IntentRouting($this->payments);
        $skipped = [];
        $last = null;
        foreach ($routing->decision->route() as $candidate) {
            $attempt = clone $template;
            $attempt->reference = CheckoutRequest::newReference();
            $amount = $candidate->amount ?? $intent->amount;
            $extra = self::ruleSurcharge($routing->plan, $candidate->gateway, null, $amount);
            $attempt->amount = new Money($amount->minor + $extra, $amount->currency);
            if ($extra > 0) {
                $attempt->metadata['egypay_surcharge_minor'] = $extra;
            }
            if ($routing->decision->routeRule !== null) {
                $attempt->metadata['egypay_routing_rule'] = $routing->decision->routeRule;
            }
            try {
                $started = $this->payments->start($owner, $candidate->gateway, $attempt, $intent->id, null, $routing->columns($intent, $candidate));
            } catch (EgypayException $error) {
                if (! $error->allowsFailover()) {
                    throw $error;
                }
                $skipped[] = $intents->skipped($candidate->gateway, $error, $attempt->reference);
                $last = $error;

                continue;
            }

            return IntentRouting::withIntent($started, $this->reload($owner, $intent), $skipped);
        }

        throw $last ?? EgypayException::noGateway();
    }

    /** The rules path of an execute: the chosen gateway must be in the decision. */
    public function execute(Owner $owner, PaymentIntent $intent, CheckoutRequest $request, string $gateway, ?string $method): ?StartedPayment
    {
        $routing = $this->routingFor($owner, $intent, null, $method === null ? [] : [$method]);
        if ($routing === null) {
            return null;
        }
        $plan = $routing->plan;
        if (isset($plan->deny[$gateway])) {
            throw EgypayException::notAllowed($gateway, "denied by rule {$plan->deny[$gateway]}");
        }
        if ($plan->allowOnly !== null && ! in_array($gateway, $plan->allowOnly, true)) {
            throw EgypayException::notAllowed($gateway, "not in the rules' allow-list");
        }
        $candidate = $routing->decision->candidate($gateway);
        if ($candidate === null) {
            foreach ($routing->decision->dropped as $dropped) {
                if ($dropped->gateway === $gateway) {
                    throw EgypayException::unavailable($gateway, $dropped->reason ?? '');
                }
            }
            throw EgypayException::notAllowed($gateway, 'not offered for this intent');
        }
        $amount = $candidate->amount ?? $intent->amount;
        $extra = $this->payments->egypay()->fees()->surchargeFor($gateway, $amount, $method)->minor
            + self::ruleSurcharge($plan, $gateway, $method, $amount);
        $request->amount = new Money($amount->minor + $extra, $amount->currency);
        if ($extra > 0) {
            $request->metadata['egypay_surcharge_minor'] = $extra;
        }
        if ($routing->decision->routeRule !== null) {
            $request->metadata['egypay_routing_rule'] = $routing->decision->routeRule;
        }
        $started = $this->payments->start($owner, $gateway, $request, $intent->id, null, $routing->columns($intent, $candidate));

        return IntentRouting::withIntent($started, $this->reload($owner, $intent));
    }

    /**
     * The picker rows of the rules path, null when the scope has no rules.
     *
     * @return list<GatewayOption>|null
     */
    public function options(Owner $owner, PaymentIntent $intent): ?array
    {
        $routing = $this->routingFor($owner, $intent);
        if ($routing === null) {
            return null;
        }
        $fees = $this->payments->egypay()->fees();
        $options = [];
        foreach ([...$routing->decision->candidates, ...$routing->decision->dropped] as $candidate) {
            if ($candidate->reason === 'not_configured') {
                continue;
            }
            try {
                $driver = $this->payments->driverFor($owner, $candidate->gateway);
            } catch (EgypayException) {
                continue;
            }
            $driverConfig = $driver->config();
            $amount = $candidate->amount ?? $intent->amount;
            $methods = $candidate->methods !== [] ? $candidate->methods : $driver->capabilities()->methods;
            foreach ($methods as $method) {
                $extra = $fees->surchargeFor($candidate->gateway, $amount, $method)->minor
                    + self::ruleSurcharge($routing->plan, $candidate->gateway, $method, $amount);
                $total = new Money($amount->minor + $extra, $amount->currency);
                $reason = $candidate->reason ?? ($intent->isOpen() ? null : "the intent is {$intent->status}");
                $options[] = new GatewayOption(
                    gateway: $candidate->gateway,
                    driver: $driverConfig->driver,
                    label: $candidate->label ?? $driverConfig->label(),
                    logo: $driverConfig->logo(),
                    method: $method,
                    total: $total,
                    surcharge: new Money($extra, $amount->currency),
                    fees: $fees->quote($candidate->gateway, $total, $method, false),
                    available: $candidate->available && $intent->isOpen(),
                    reason: $reason,
                    baseAmount: $amount->currency->equals($intent->amount->currency) ? null : $intent->amount,
                    rate: $candidate->rate,
                    role: $candidate->role,
                );
            }
        }

        return $options;
    }

    /** The intent as stored now (its plan and country may have just been stored). */
    private function reload(Owner $owner, PaymentIntent $intent): PaymentIntent
    {
        return $this->payments->inStorage($owner, fn () => Intents::findId($intent->id)) ?? $intent;
    }

    /** A surcharge from the rules for `$gateway`/`$method` on `$amount`, in minor units of its currency. */
    public static function ruleSurcharge(Plan $plan, string $gateway, ?string $method, Money $amount): int
    {
        $total = 0;
        $code = $amount->currency->code;
        foreach ($plan->surcharge ?? [] as $spec) {
            if (($spec->gateway !== null && $spec->gateway !== $gateway)
                || ($spec->method !== null && $spec->method !== $method)
                || ($spec->currency !== null && strcasecmp($spec->currency, $code) !== 0)) {
                continue;
            }
            $total += max(0, self::specPart($spec, $amount));
        }

        return $total;
    }

    private static function specPart(SurchargeSpec $spec, Money $amount): int
    {
        $code = $amount->currency->code;
        $inCurrency = fn ($money) => $money !== null && strcasecmp($money->currency, $code) === 0 ? $money->minorUnits() : null;
        $part = 0;
        if ($spec->bps !== null && preg_match('/^-?\d+$/', $spec->bps) === 1) {
            // Half-up on the basis points, like the fee schedule.
            $part += intdiv($amount->minor * (int) $spec->bps + 5_000, 10_000);
        }
        $part += $inCurrency($spec->fixed) ?? 0;
        $min = $inCurrency($spec->min);
        if ($min !== null) {
            $part = max($part, $min);
        }
        $max = $inCurrency($spec->max);
        if ($max !== null) {
            $part = min($part, $max);
        }

        return $part;
    }

    /** Whether a candidate presents in another currency than the intent. */
    public static function converted(PaymentIntent $intent, Candidate $candidate): bool
    {
        return $candidate->currency !== $intent->amount->currency->code;
    }
}
