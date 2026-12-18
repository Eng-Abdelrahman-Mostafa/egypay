<?php

declare(strict_types=1);

namespace Egypay\Routing;

use DateTimeImmutable;
use DateTimeInterface;
use DateTimeZone;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;
use Egypay\Money\Money;

/**
 * The pure evaluation: rules + context + clock → a {@see Plan} (what is stored on an intent), and
 * plan + gateway facts → a {@see Decision} (re-run whenever the stored plan is used). Nothing here
 * does I/O or reads a clock.
 */
final class Evaluator
{
    private const DAYS = [1 => 'mon', 2 => 'tue', 3 => 'wed', 4 => 'thu', 5 => 'fri', 6 => 'sat', 7 => 'sun'];

    /** @var array<string, string>|null lower-cased IANA name → name */
    private static ?array $zones = null;

    /** Steps 1–6 in one go. */
    public static function evaluate(MergedRules $rules, RoutingContext $context, GatewayFacts $facts, DateTimeInterface $now, bool $verbose = false, ?FxConverter $fx = null): Decision
    {
        return self::refilter(self::plan($rules, $context, $now, $verbose), $context, $facts, $fx);
    }

    /**
     * Steps 1–3: match the rules against the context.
     *
     * @param  bool  $verbose  also record rules that weren't evaluated (disabled, after the first route match)
     */
    public static function plan(MergedRules $rules, RoutingContext $context, DateTimeInterface $now, bool $verbose = false): Plan
    {
        $country = $context->resolveCountry();
        $plan = new Plan(
            rulesHash: $rules->hash(),
            legacy: $rules->isLegacy(),
            route: new RouteSource,
            default: $rules->default,
            country: $country,
            context: $context->redacted(),
        );
        $constraintMarkup = null;
        $routeMarkup = null;
        $routed = false;
        foreach ($rules->rules as $merged) {
            $rule = $merged->rule;
            if (! $rule->enabled) {
                if ($verbose) {
                    $plan->steps[] = new TraceStep($rule->id, $rule->kind->value, false, 'disabled');
                }

                continue;
            }
            if ($rule->kind === RuleKind::Route && $routed) {
                if ($verbose) {
                    $plan->steps[] = new TraceStep($rule->id, 'route', false, 'earlier_route_matched');
                }

                continue;
            }
            $conditions = [];
            $matched = $rule->when === null || self::matches($rule->when, $context, $country, $now, $conditions);
            $plan->steps[] = new TraceStep($rule->id, $rule->kind->value, $matched, null, $conditions);
            if (! $matched) {
                continue;
            }
            $then = $rule->then;
            array_push($plan->tags, ...$then->tags);
            if ($rule->kind === RuleKind::Constrain) {
                $plan->constraints[] = $rule->id;
                foreach ($then->deny as $gateway) {
                    $plan->deny[$gateway] ??= $rule->id;
                }
                ksort($plan->deny, SORT_STRING);
                if ($then->allowOnly !== []) {
                    $plan->allowOnly = self::intersect($plan->allowOnly, $then->allowOnly);
                }
                if ($then->methods !== null) {
                    $plan->allowMethods = self::intersect($plan->allowMethods, array_map('strtolower', $then->methods));
                }
                $plan->denyMethods = AttrValue::sorted([...$plan->denyMethods, ...array_map('strtolower', $then->denyMethods)]);
                if ($plan->forcedCurrency === null && $then->currency !== null) {
                    $plan->forcedCurrency = [$then->currency, $rule->id];
                }
                if ($plan->surcharge === null) {
                    $plan->surcharge = $then->surcharge;
                }
                $constraintMarkup ??= $then->markup();
            } else {
                $routed = true;
                $plan->route = new RouteSource($rule->id, $then->gateways, $then->currency, $then->fallback ?? Fallback::None, $then->picker ?? Picker::Listed);
                $plan->countrySensitive = $then->countrySensitive;
                $routeMarkup = $then->markup();
            }
        }
        $plan->markupBps = $constraintMarkup ?? $routeMarkup;

        return $plan;
    }

    /**
     * Steps 4–6: filter the plan's candidates with the facts of the moment.
     *
     * @param  FxConverter|null  $fx  the conversion (default: {@see ExactFxConverter})
     */
    public static function refilter(Plan $plan, RoutingContext $context, GatewayFacts $facts, ?FxConverter $fx = null): Decision
    {
        $fx ??= new ExactFxConverter;
        $decision = new Decision(
            rulesHash: $plan->rulesHash,
            constraints: $plan->constraints,
            countrySensitive: $plan->countrySensitive,
            tags: $plan->tags,
            country: $plan->country,
            context: $plan->context,
            steps: $plan->steps,
            legacy: $plan->legacy,
        );
        if ($plan->route->isDefault()) {
            [$entries, $picker] = self::defaultEntries($plan, $facts);
            $routeCurrency = null;
            $fallback = Fallback::None;
        } else {
            $decision->routeRule = $plan->route->rule;
            $entries = $plan->route->gateways;
            $routeCurrency = $plan->route->currency;
            $fallback = $plan->route->fallback;
            $picker = $plan->route->picker;
        }
        self::run($plan, $context, $facts, $fx, $entries, $routeCurrency, $picker, $decision);
        if (! self::routable($decision) && $fallback === Fallback::Default) {
            $decision->fallbackUsed = true;
            $decision->candidates = [];
            [$entries, $picker] = self::defaultEntries($plan, $facts);
            self::run($plan, $context, $facts, $fx, $entries, null, $picker, $decision);
        }
        if (! self::routable($decision)) {
            $decision->error = 'no_gateway';
        }

        return $decision;
    }

    private static function routable(Decision $decision): bool
    {
        foreach ($decision->candidates as $candidate) {
            if ($candidate->role === Role::Route) {
                return true;
            }
        }

        return false;
    }

    /** @return array{0: list<RouteEntry>, 1: Picker} */
    private static function defaultEntries(Plan $plan, GatewayFacts $facts): array
    {
        $default = $plan->default;
        $entries = match ($default->use) {
            DefaultUse::SettingsRoute => array_map(fn (string $name) => new RouteEntry($name), $facts->settingsRoute),
            DefaultUse::Gateways => $default->gateways,
            DefaultUse::None => [],
        };

        return [$entries, $default->picker ?? Picker::ListedThenConfigured];
    }

    /** @param  list<RouteEntry>  $entries */
    private static function run(Plan $plan, RoutingContext $context, GatewayFacts $facts, FxConverter $fx, array $entries, ?CurrencyChoice $routeCurrency, Picker $picker, Decision $decision): void
    {
        $seen = [];
        $all = [];
        foreach ($entries as $entry) {
            if (! isset($seen[$entry->gateway])) {
                $seen[$entry->gateway] = true;
                $all[] = [$entry, Role::Route, $entry->currency ?? $routeCurrency];
            }
        }
        if ($picker === Picker::ListedThenConfigured) {
            foreach (array_keys($facts->gateways) as $name) {
                $name = (string) $name;
                if (! isset($seen[$name])) {
                    $seen[$name] = true;
                    $all[] = [new RouteEntry($name), Role::PickerOnly, null];
                }
            }
        }
        foreach ($all as [$entry, $role, $currency]) {
            $candidate = self::candidate($plan, $context, $facts, $fx, $entry, $role, $currency);
            if ($candidate->available) {
                $decision->candidates[] = $candidate;
            } else {
                $decision->dropped[] = $candidate;
            }
        }
    }

    private static function candidate(Plan $plan, RoutingContext $context, GatewayFacts $facts, FxConverter $fx, RouteEntry $entry, Role $role, ?CurrencyChoice $entryCurrency): Candidate
    {
        $base = $context->amount;
        $candidate = new Candidate($entry->gateway, $role, $base->currency->code, label: $entry->label);
        $drop = function (string $reason) use ($candidate): Candidate {
            $candidate->reason = $reason;

            return $candidate;
        };
        if (isset($plan->deny[$entry->gateway])) {
            return $drop("denied_by:{$plan->deny[$entry->gateway]}");
        }
        if ($plan->allowOnly !== null && ! in_array($entry->gateway, $plan->allowOnly, true)) {
            return $drop('not_in_allow_only');
        }
        $fact = $facts->gateways[$entry->gateway] ?? null;
        if ($fact === null || ! $fact->configured) {
            return $drop('not_configured');
        }
        $candidate->label ??= $fact->label;
        if (! $fact->enabled) {
            return $drop('disabled');
        }
        if ($fact->circuitOpen) {
            return $drop('circuit_open');
        }
        // The presentment currency: a constraint forces, else the entry, else the route, else base.
        $choice = $plan->forcedCurrency[0] ?? $entryCurrency ?? CurrencyChoice::base();
        if ($choice->isBase()) {
            $currency = $base->currency->code;
        } elseif ($choice->isLocal()) {
            $local = $plan->country->value === null ? null : $facts->localCurrency($plan->country->value);
            $currency = match (true) {
                $local !== null && $fact->takes($local) => $local,
                $entry->currencyFallback !== null => strtoupper($entry->currencyFallback),
                $local !== null => $local,
                default => $base->currency->code,
            };
        } else {
            $currency = $choice->value;
        }
        $candidate->currency = $currency;
        if (! $fact->takes($currency)) {
            return $drop("currency_unsupported:{$currency}");
        }
        // Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency,
        // ∩ the requested ones. A gateway with no known methods and no listed ones offers its own.
        $offered = array_map('strtolower', $fact->methods);
        $requested = $context->normalizedMethods();
        $unknown = $offered === [] && $entry->methods === null;
        if ($unknown) {
            $methods = $requested;
        } elseif ($entry->methods !== null) {
            $methods = array_values(array_filter(
                array_map('strtolower', $entry->methods),
                fn (string $method) => $offered === [] || in_array($method, $offered, true),
            ));
        } else {
            $methods = $offered;
        }
        $methods = array_values(array_filter($methods, function (string $method) use ($plan, $fact, $currency, $requested): bool {
            if ($plan->allowMethods !== null && ! in_array($method, $plan->allowMethods, true)) {
                return false;
            }
            if (in_array($method, $plan->denyMethods, true)) {
                return false;
            }
            $list = $fact->methodCurrencies[$method] ?? null;
            if ($list !== null && ! in_array(strtoupper($currency), array_map('strtoupper', $list), true)) {
                return false;
            }

            return $requested === [] || in_array($method, $requested, true);
        }));
        if ($methods === [] && ! ($unknown && $requested === [])) {
            return $drop('method_unavailable');
        }
        $candidate->methods = $methods;
        // The amount, converted once with the gateway's step.
        try {
            $to = Currency::of($currency);
        } catch (EgypayException) {
            return $drop("currency_unsupported:{$currency}");
        }
        $rate = $facts->findRate($base->currency, $to);
        if ($rate === null) {
            return $drop('rate_not_found');
        }
        $markup = $to->equals($base->currency) ? 0 : ($plan->markupBps ?? $facts->fx->markupBps);
        try {
            $amount = $fx->convert($base, $rate, $facts->fx->rounding, $markup, $fact->step($currency));
        } catch (FxConversionFailed $error) {
            return $drop($error->reason);
        }
        if (! $to->equals($base->currency)) {
            $candidate->rate = $rate;
        }
        $candidate->amount = $amount;
        $limit = $fact->limits[$currency] ?? null;
        if ($limit !== null) {
            if ($limit->min() !== null && $amount->minor < $limit->min()) {
                return $drop('below_minimum');
            }
            if ($limit->max() !== null && $amount->minor > $limit->max()) {
                return $drop('above_maximum');
            }
        }
        $candidate->available = true;

        return $candidate;
    }

    /**
     * @param  list<string>|null  $existing
     * @param  list<string>  $list
     * @return list<string>
     */
    private static function intersect(?array $existing, array $list): array
    {
        $set = AttrValue::sorted($list);

        return $existing === null ? $set : array_values(array_intersect($existing, $set));
    }

    /**
     * Evaluate a condition tree, recording leaf outcomes.
     *
     * @param  list<TraceCondition>  $trace
     */
    private static function matches(Condition $condition, RoutingContext $context, CountryResolution $country, DateTimeInterface $now, array &$trace): bool
    {
        switch ($condition->type) {
            case Condition::ALL:
                foreach ($condition->children as $child) {
                    if (! self::matches($child, $context, $country, $now, $trace)) {
                        return false;
                    }
                }

                return true;
            case Condition::ANY:
                foreach ($condition->children as $child) {
                    if (self::matches($child, $context, $country, $now, $trace)) {
                        return true;
                    }
                }

                return false;
            case Condition::NOT:
                return ! self::matches($condition->child(), $context, $country, $now, $trace);
        }
        $leaf = $condition->leaf;
        if ($leaf === null) {
            return false;
        }
        $actual = $leaf->attr === 'now' ? null : $context->value($leaf->attr, $country);
        $result = self::leafMatches($leaf, $actual, $now);
        $recorded = match (true) {
            Attributes::isRedacted($leaf->attr) => null,
            $leaf->attr === 'now' => self::timestamp($now),
            default => $actual?->toJson(),
        };
        $trace[] = new TraceCondition($leaf->attr, $leaf->op->value, $recorded, $result);

        return $result;
    }

    /** A rule operand normalised the way the attribute is. */
    private static function operand(string $attr, string $value): string
    {
        if (Attributes::isCountry($attr) || $attr === 'currency') {
            return strtoupper(trim($value));
        }

        return Attributes::isLowercase($attr) ? strtolower(trim($value)) : $value;
    }

    /** One leaf. A missing attribute makes every operator false except `missing` (and `any`). */
    public static function leafMatches(Leaf $leaf, ?AttrValue $actual, DateTimeInterface $now): bool
    {
        switch ($leaf->op) {
            case Op::Any:
                return true;
            case Op::Missing:
                return $leaf->attr !== 'now' && $actual === null;
            case Op::Time:
                return self::timeMatches($leaf, $now);
            default:
                break;
        }
        if ($actual === null) {
            return false;
        }
        $values = array_map(fn (string $value) => self::operand($leaf->attr, $value), $leaf->values ?? []);
        $value = $actual->value;
        if ($leaf->op === Op::Exists) {
            return true;
        }
        if (is_string($value)) {
            return match ($leaf->op) {
                Op::Eq, Op::Ne => ($leaf->op === Op::Eq) === (is_string($leaf->value) && self::operand($leaf->attr, $leaf->value) === $value),
                Op::In => in_array($value, $values, true),
                Op::NotIn => ! in_array($value, $values, true),
                default => false,
            };
        }
        if (is_bool($value)) {
            return match ($leaf->op) {
                Op::Eq, Op::Ne => ($leaf->op === Op::Eq) === (is_bool($leaf->value) && $leaf->value === $value),
                default => false,
            };
        }
        if (is_array($value)) {
            $shared = array_intersect($value, $values) !== [];

            return match ($leaf->op) {
                Op::In, Op::Intersects => $shared,
                Op::NotIn, Op::Disjoint => ! $shared,
                Op::ContainsAll => array_diff($values, $value) === [],
                default => false,
            };
        }

        return $leaf->op === Op::Between && self::between($leaf, $value);
    }

    private static function between(Leaf $leaf, Money $amount): bool
    {
        foreach ([[$leaf->min, true], [$leaf->max, false]] as [$bound, $isMin]) {
            if ($bound === null) {
                continue;
            }
            if (strcasecmp(trim($bound->currency), $amount->currency->code) !== 0) {
                return false;
            }
            $minor = $bound->minorUnits();
            if ($minor === null) {
                return false;
            }
            if ($isMin ? $amount->minor < $minor : $amount->minor >= $minor) {
                return false;
            }
        }

        return true;
    }

    /** `HH:MM` as minutes since midnight (24:00 allowed). */
    private static function parseHhmm(string $text): ?int
    {
        $parts = explode(':', $text, 2);
        if (count($parts) !== 2) {
            return null;
        }
        $hours = Decoder::parseInt($parts[0]);
        $minutes = Decoder::parseInt($parts[1]);
        if ($hours === null || $minutes === null || $hours < 0 || $hours > 24 || $minutes < 0 || $minutes >= 60) {
            return null;
        }
        $total = $hours * 60 + $minutes;

        return $total <= 24 * 60 ? $total : null;
    }

    private static function timeMatches(Leaf $leaf, DateTimeInterface $now): bool
    {
        $zone = $leaf->tz === null ? null : self::timeZone($leaf->tz);
        if ($zone === null) {
            return false;
        }
        $local = DateTimeImmutable::createFromInterface($now)->setTimezone($zone);
        $minute = (int) $local->format('G') * 60 + (int) $local->format('i');
        $from = $leaf->from === null ? 0 : self::parseHhmm($leaf->from);
        $to = $leaf->to === null ? 24 * 60 : self::parseHhmm($leaf->to);
        if ($from === null || $to === null) {
            return false;
        }
        $weekday = (int) $local->format('N');
        $today = self::DAYS[$weekday];
        $yesterday = self::DAYS[$weekday === 1 ? 7 : $weekday - 1];
        $listed = fn (string $day) => $leaf->days === null || in_array($day, $leaf->days, true);
        if ($from <= $to) {
            return $listed($today) && $minute >= $from && $minute < $to;
        }

        // Spans midnight: the window belongs to the day it starts.
        return ($listed($today) && $minute >= $from) || ($listed($yesterday) && $minute < $to);
    }

    /** Whether `$tz` is a known IANA time zone. */
    public static function isTimeZone(string $tz): bool
    {
        return self::timeZone($tz) !== null;
    }

    private static function timeZone(string $tz): ?DateTimeZone
    {
        if (self::$zones === null) {
            self::$zones = [];
            foreach (DateTimeZone::listIdentifiers(DateTimeZone::ALL_WITH_BC) as $name) {
                self::$zones[strtolower($name)] = $name;
            }
        }
        $name = self::$zones[strtolower($tz)] ?? null;

        return $name === null ? null : new DateTimeZone($name);
    }

    /** An instant as RFC 3339 in UTC (`2026-12-18T09:30:00Z`). */
    public static function timestamp(DateTimeInterface $now): string
    {
        $utc = DateTimeImmutable::createFromInterface($now)->setTimezone(new DateTimeZone('UTC'));
        $micros = (int) $utc->format('u');
        $fraction = $micros === 0 ? '' : '.'.rtrim(sprintf('%06d', $micros), '0');

        return $utc->format('Y-m-d\TH:i:s').$fraction.'Z';
    }
}
