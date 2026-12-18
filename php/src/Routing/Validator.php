<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use stdClass;

/**
 * Rule validation against the owner's gateways.
 *
 * Errors: `schema`, `duplicate_id`, `unknown_attribute`, `unknown_operator`, `bad_operand`,
 * `post_hoc_attribute`, `invalid_country`, `invalid_currency`, `invalid_timezone`, `range_empty`,
 * `unknown_gateway`, `currency_unsupported`, `method_unsupported`, `fx_unavailable`,
 * `fixed_fee_without_currency`, `empty_route`. Warnings: `gateway_not_configured`,
 * `unreachable_rule`, `conflicting_currency`, `locked_override_ignored`,
 * `not_operator_on_missing`, `no_catch_all`.
 */
final class Validator
{
    private const DAYS = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];

    /**
     * Validate a rule-set document as stored (JSON text, or a decoded value): its shape first,
     * then everything {@see validate()} checks.
     *
     * @param  bool  $fxAvailable  an exchange-rate source is registered (conversions are possible)
     */
    public static function validateJson(mixed $document, GatewayFacts $facts, bool $fxAvailable): Report
    {
        $report = new Report;
        if (is_string($document)) {
            $decoded = json_decode($document, false, 512, JSON_BIGINT_AS_STRING);
            if ($decoded === null && json_last_error() !== JSON_ERROR_NONE) {
                $report->error('schema', null, 'invalid routing rules: '.json_last_error_msg());

                return $report;
            }
            $document = $decoded;
        }
        $document = Decoder::value($document);
        // Codes a typed parse would fold into `schema`.
        $rules = $document instanceof stdClass ? ($document->rules ?? null) : null;
        if (is_array($rules)) {
            $ids = [];
            foreach ($rules as $rule) {
                $id = $rule instanceof stdClass && is_string($rule->id ?? null) ? $rule->id : '';
                if ($id !== '' && isset($ids[$id])) {
                    $report->error('duplicate_id', $id, "rule id `{$id}` appears twice");
                }
                $ids[$id] = true;
                if ($rule instanceof stdClass && property_exists($rule, 'when')) {
                    self::scanOperators($rule->when, $id, $report);
                }
            }
        }
        if ($report->errors !== []) {
            return $report;
        }
        try {
            $set = RuleSet::decode($document);
        } catch (EgypayException $error) {
            $report->error('schema', null, $error->getMessage());

            return $report;
        }
        if ($set->version !== '1') {
            $report->error('schema', null, "version `{$set->version}` is not supported (expected \"1\")");

            return $report;
        }
        $rest = self::validate(Merger::single($set), $facts, $fxAvailable);
        array_push($report->errors, ...$rest->errors);
        array_push($report->warnings, ...$rest->warnings);

        return $report;
    }

    private static function scanOperators(mixed $condition, string $rule, Report $report): void
    {
        if (! $condition instanceof stdClass) {
            return;
        }
        foreach (['all', 'any'] as $key) {
            if (is_array($condition->{$key} ?? null)) {
                foreach ($condition->{$key} as $child) {
                    self::scanOperators($child, $rule, $report);
                }
            }
        }
        if (property_exists($condition, 'not')) {
            self::scanOperators($condition->not, $rule, $report);
        }
        $op = $condition->op ?? null;
        if (is_string($op) && Op::tryFrom($op) === null) {
            $report->error('unknown_operator', $rule, "unknown operator `{$op}`");
        }
    }

    /**
     * Validate merged rules against the owner's gateways.
     *
     * @param  bool  $fxAvailable  an exchange-rate source is registered (conversions are possible)
     */
    public static function validate(MergedRules $rules, GatewayFacts $facts, bool $fxAvailable): Report
    {
        $report = new Report;
        $routeCatchAll = null;
        $forced = [];
        $hasCatchAll = false;
        foreach ($rules->rules as $merged) {
            $rule = $merged->rule;
            try {
                $rule->checkShape();
            } catch (EgypayException $error) {
                $code = $rule->kind === RuleKind::Route && $rule->then->gateways === [] ? 'empty_route' : 'bad_operand';
                $report->error($code, $rule->id, $error->getMessage());
            }
            if ($rule->when !== null) {
                self::checkCondition($rule->when, $rule, $report);
            }
            self::checkAction($rule, $facts, $fxAvailable, $report);
            if (! $rule->enabled) {
                continue;
            }
            if ($rule->kind === RuleKind::Route) {
                if ($routeCatchAll !== null) {
                    $report->warning('unreachable_rule', $rule->id, "route rule `{$rule->id}` never runs: `{$routeCatchAll}` matches everything before it");
                }
                if (self::isCatchAll($rule->when)) {
                    $hasCatchAll = true;
                    $routeCatchAll ??= $rule->id;
                }
            } elseif ($rule->then->currency !== null) {
                $forced[] = [$rule->then->currency->value, $rule->id];
            }
        }
        if (count(array_unique(array_column($forced, 0))) > 1) {
            foreach ($forced as [, $id]) {
                $report->warning('conflicting_currency', $id, 'constraints force different currencies; the first matching one wins');
            }
        }
        if ($rules->default->use === DefaultUse::None && ! $hasCatchAll) {
            $report->warning('no_catch_all', null, 'the default is `none` and no route rule matches everything: some checkouts get no gateway');
        }
        foreach ($rules->default->gateways as $entry) {
            self::checkEntry('default', $entry, null, $facts, $fxAvailable, $report);
        }

        return $report;
    }

    private static function isCatchAll(?Condition $when): bool
    {
        if ($when === null) {
            return true;
        }

        return match ($when->type) {
            Condition::LEAF => $when->leaf?->op === Op::Any,
            Condition::ALL => array_reduce($when->children, fn (bool $carry, Condition $child) => $carry && self::isCatchAll($child), true),
            default => false,
        };
    }

    /** Attributes that always have a value. */
    private static function alwaysPresent(string $attribute): bool
    {
        return in_array($attribute, ['currency', 'amount', 'now', 'ip.anonymous'], true);
    }

    private static function checkCondition(Condition $condition, Rule $rule, Report $report): void
    {
        if ($condition->type === Condition::LEAF) {
            if ($condition->leaf !== null) {
                self::checkLeaf($condition->leaf, $rule, $report);
            }

            return;
        }
        if ($condition->type === Condition::NOT) {
            $leaf = $condition->child()->leaf;
            if ($leaf !== null && ! self::alwaysPresent($leaf->attr) && ! in_array($leaf->op, [Op::Exists, Op::Missing, Op::Any], true)) {
                $report->warning('not_operator_on_missing', $rule->id, "`not` around `{$leaf->op->value}` is also true when `{$leaf->attr}` is missing; `not_in`/`ne` are false then");
            }
        }
        foreach ($condition->children as $child) {
            self::checkCondition($child, $rule, $report);
        }
    }

    private static function checkLeaf(Leaf $leaf, Rule $rule, Report $report): void
    {
        $id = $rule->id;
        if (in_array($leaf->attr, Attributes::POST_HOC, true)) {
            $report->error('post_hoc_attribute', $id, "`{$leaf->attr}` is known only after the payment; it can't route");

            return;
        }
        if (! Attributes::isAttribute($leaf->attr)) {
            $report->error('unknown_attribute', $id, "unknown attribute `{$leaf->attr}`");

            return;
        }
        $setAttribute = in_array($leaf->attr, ['customer.groups', 'methods'], true);
        $bad = fn (string $what) => $report->error('bad_operand', $id, $what);
        if (in_array($leaf->op, [Op::Eq, Op::Ne], true) && $setAttribute) {
            $bad("`{$leaf->attr}` is a set: use intersects / contains_all");
        } elseif (in_array($leaf->op, [Op::Intersects, Op::Disjoint, Op::ContainsAll], true) && ! $setAttribute) {
            $bad("`{$leaf->op->value}` on `{$leaf->attr}` (not a set)");
        } elseif ($leaf->op === Op::Between && $leaf->attr !== 'amount') {
            $bad('`between` applies only to `amount`');
        } elseif ($leaf->op === Op::Time) {
            if ($leaf->tz !== null && ! Evaluator::isTimeZone($leaf->tz)) {
                $report->error('invalid_timezone', $id, "unknown time zone `{$leaf->tz}`");
            }
            $daysOk = array_diff($leaf->days ?? [], self::DAYS) === [];
            if (! $daysOk || ! self::isHhmm($leaf->from) || ! self::isHhmm($leaf->to)) {
                $bad('`time` needs days mon…sun and HH:MM bounds');
            }
        }
        $operands = $leaf->values ?? [];
        if (is_string($leaf->value)) {
            $operands[] = $leaf->value;
        }
        if (Attributes::isCountry($leaf->attr)) {
            foreach ($operands as $value) {
                if (Country::normalize($value) === null) {
                    $report->error('invalid_country', $id, "`{$value}` is not an ISO 3166-1 alpha-2 code");
                }
            }
        }
        if ($leaf->attr === 'currency') {
            foreach ($operands as $value) {
                if (! self::isCurrency($value)) {
                    $report->error('invalid_currency', $id, "`{$value}` is not an ISO 4217 code");
                }
            }
        }
        if ($leaf->op === Op::Between) {
            $currencies = [];
            $bounds = [];
            foreach ([$leaf->min, $leaf->max] as $bound) {
                if ($bound === null) {
                    continue;
                }
                if (! self::isCurrency($bound->currency)) {
                    $report->error('invalid_currency', $id, "`{$bound->currency}` is not an ISO 4217 code");
                }
                $currencies[strtoupper(trim($bound->currency))] = true;
                $minor = $bound->minorUnits();
                if ($minor === null) {
                    $bad("`{$bound->minor}` is not minor units");
                } else {
                    $bounds[] = $minor;
                }
            }
            $empty = count($currencies) > 1
                || ($leaf->min !== null && $leaf->max !== null && count($bounds) === 2 && $bounds[0] >= $bounds[1]);
            if ($empty) {
                $report->error('range_empty', $id, '`between` with min ≥ max, or bounds in different currencies');
            }
        }
    }

    /** `HH:MM` with hours ≤ 24 (24 only as 24:00) and minutes < 60; absent is fine. */
    private static function isHhmm(?string $text): bool
    {
        if ($text === null) {
            return true;
        }
        if (strlen($text) !== 5 || $text[2] !== ':') {
            return false;
        }
        $hours = substr($text, 0, 2);
        $minutes = substr($text, 3);
        $unsigned = fn (string $part) => preg_match('/^\+?\d+$/D', $part) === 1 ? (int) ltrim($part, '+') : null;
        $h = $unsigned($hours);
        $m = $unsigned($minutes);

        return $h !== null && $h <= 24 && $m !== null && $m < 60 && ($hours !== '24' || $minutes === '00');
    }

    private static function isCurrency(string $code): bool
    {
        return preg_match('/^[A-Za-z]{3}$/D', trim($code)) === 1;
    }

    private static function checkAction(Rule $rule, GatewayFacts $facts, bool $fxAvailable, Report $report): void
    {
        $then = $rule->then;
        foreach ([...$then->deny, ...$then->allowOnly] as $name) {
            if (! isset($facts->gateways[$name])) {
                $report->error('unknown_gateway', $rule->id, "unknown gateway `{$name}`");
            }
        }
        if ($then->currency !== null) {
            self::checkChoice($rule->id, $then->currency, null, $fxAvailable, $report);
        }
        foreach ($then->gateways as $entry) {
            self::checkEntry($rule->id, $entry, $then->currency, $facts, $fxAvailable, $report);
        }
        if ($then->markupBps !== null && $then->markup() === null) {
            $report->error('bad_operand', $rule->id, '`markup_bps` must be a non-negative integer string');
        }
        foreach ($then->surcharge ?? [] as $surcharge) {
            if ($surcharge->fixed !== null && ! self::isCurrency($surcharge->fixed->currency)) {
                $report->error('fixed_fee_without_currency', $rule->id, 'a fixed surcharge must name its currency');
            }
        }
    }

    private static function checkChoice(string $rule, CurrencyChoice $choice, ?GatewayFact $fact, bool $fxAvailable, Report $report): void
    {
        if ($choice->isBase()) {
            return;
        }
        if ($choice->isLocal()) {
            if (! $fxAvailable) {
                $report->error('fx_unavailable', $rule, '`currency: local` converts, but no exchange-rate source is registered');
            }

            return;
        }
        $code = $choice->value;
        if (! self::isCurrency($code)) {
            $report->error('invalid_currency', $rule, "`{$code}` is not an ISO 4217 code");

            return;
        }
        if (! $fxAvailable) {
            $report->error('fx_unavailable', $rule, "presenting in {$code} converts, but no exchange-rate source is registered");
        }
        if ($fact !== null && ! $fact->takes($code)) {
            $report->error('currency_unsupported', $rule, "the gateway doesn't take {$code}");
        }
    }

    private static function checkEntry(string $rule, RouteEntry $entry, ?CurrencyChoice $routeCurrency, GatewayFacts $facts, bool $fxAvailable, Report $report): void
    {
        $fact = $facts->gateways[$entry->gateway] ?? null;
        if ($fact === null) {
            $report->error('unknown_gateway', $rule, "unknown gateway `{$entry->gateway}`");

            return;
        }
        if (! $fact->configured) {
            $report->warning('gateway_not_configured', $rule, "`{$entry->gateway}` has no credentials for this owner");
        }
        $choice = $entry->currency ?? $routeCurrency;
        if ($entry->currency !== null) {
            self::checkChoice($rule, $entry->currency, $fact, $fxAvailable, $report);
        } elseif ($choice !== null && $choice->isCode() && ! $fact->takes($choice->value)) {
            $report->error('currency_unsupported', $rule, "`{$entry->gateway}` doesn't take {$choice->value}");
        }
        if ($entry->currencyFallback !== null) {
            self::checkChoice($rule, CurrencyChoice::parse(strtoupper($entry->currencyFallback)), $fact, $fxAvailable, $report);
        }
        $fixed = $choice !== null && $choice->isCode() ? $choice->value : null;
        foreach ($entry->methods ?? [] as $method) {
            $method = strtolower($method);
            if ($fact->methods !== [] && ! in_array($method, array_map('strtolower', $fact->methods), true)) {
                $report->error('method_unsupported', $rule, "`{$entry->gateway}` doesn't offer `{$method}`");
            } elseif ($fixed !== null && isset($fact->methodCurrencies[$method])
                && ! in_array(strtoupper($fixed), array_map('strtoupper', $fact->methodCurrencies[$method]), true)) {
                $report->error('method_unsupported', $rule, "`{$method}` on `{$entry->gateway}` isn't available in {$fixed}");
            }
        }
    }
}
