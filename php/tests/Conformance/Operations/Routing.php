<?php

declare(strict_types=1);

use Egypay\Routing\Candidate;
use Egypay\Routing\Decision;
use Egypay\Routing\Evaluator;
use Egypay\Routing\GatewayFacts;
use Egypay\Routing\Merger;
use Egypay\Routing\MergeResult;
use Egypay\Routing\Plan;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\RuleLayer;
use Egypay\Routing\Validator;
use Egypay\Support\Json;
use Egypay\Tests\Conformance\Vectors;

/*
 * routing.* operations (rust/tests/conformance/routing.rs). The Rust runner compares a decision
 * the way the vectors pin it: `constraints`, `fallback_used`, `legacy` and `diagnostics` only when
 * the case names them, a candidate's `methods` only when the case lists them, `dropped` in any
 * order; merge cases name the parts they pin. The actual value is projected the same way, so it
 * is read against the case's expected value.
 */

/** The case's expected value (objects as stdClass), found through the dataset name. */
$expected = function (object $test): stdClass {
    $name = method_exists($test, 'dataName') ? (string) $test->dataName() : '';
    if (preg_match('/"([^"]+)"/', $name, $match) !== 1 && preg_match('/^(egypay\..+)$/', $name, $match) !== 1) {
        throw new RuntimeException('the routing operations need the case id');
    }
    $value = Vectors::load($match[1])['expected'];

    return $value instanceof stdClass ? $value : new stdClass;
};

/** The layers of a case: `input.layers`, else `input.rules` as one central config layer. */
$layers = function (array $input, stdClass $objects): array {
    if (property_exists($objects, 'layers')) {
        return array_values(array_map(fn (mixed $layer) => RuleLayer::decode($layer), (array) $objects->layers));
    }

    return [RuleLayer::decode((object) ['owner' => 'central', 'source' => 'config', 'rules' => $objects->rules])];
};

/** The decision as the vectors pin it. */
$summary = function (Decision $decision, stdClass $want, ?MergeResult $merged = null): array {
    $withMethods = [];
    foreach ($want->candidates ?? [] as $candidate) {
        if (property_exists($candidate, 'methods')) {
            $withMethods[] = $candidate->gateway;
        }
    }
    $candidates = array_map(function (Candidate $candidate) use ($withMethods) {
        $out = [
            'gateway' => $candidate->gateway,
            'role' => $candidate->role->value,
            'currency' => $candidate->currency,
            'amount' => $candidate->amount === null ? null : (string) $candidate->amount->minor,
        ];
        if (in_array($candidate->gateway, $withMethods, true)) {
            $out['methods'] = $candidate->methods;
        }

        return $out;
    }, $decision->candidates);
    $dropped = array_map(fn (Candidate $candidate) => ['gateway' => $candidate->gateway, 'reason' => $candidate->reason], $decision->dropped);
    // `dropped` is compared as a multiset: follow the expected order when the sets agree.
    $key = fn (array|stdClass $item) => Json::encode(['gateway' => ((array) $item)['gateway'] ?? null, 'reason' => ((array) $item)['reason'] ?? null]);
    $wantDropped = array_map($key, $want->dropped ?? []);
    $gotDropped = array_map($key, $dropped);
    $sortedWant = $wantDropped;
    $sortedGot = $gotDropped;
    sort($sortedWant);
    sort($sortedGot);
    if ($sortedWant === $sortedGot) {
        $dropped = array_map(fn (string $item) => Json::decode($item), $wantDropped);
    }
    $out = [
        'route_rule' => $decision->routeRule,
        'error' => $decision->error,
        'candidates' => $candidates,
        'dropped' => $dropped,
    ];
    if (property_exists($want, 'constraints')) {
        $out['constraints'] = $decision->constraints;
    }
    if (property_exists($want, 'fallback_used')) {
        $out['fallback_used'] = $decision->fallbackUsed;
    }
    if (property_exists($want, 'legacy')) {
        $out['legacy'] = $decision->legacy;
    }
    if (property_exists($want, 'diagnostics') && $merged !== null) {
        $out['diagnostics'] = $merged->codes();
    }

    return $out;
};

$now = fn (array $input) => new DateTimeImmutable($input['now']);

return [
    'routing.evaluate' => function (array $input, stdClass $objects, mixed $test) use ($expected, $layers, $summary, $now) {
        $merged = Merger::merge($layers($input, $objects));
        $context = RoutingContext::fromSpec($input['context']);
        $plan = Evaluator::plan($merged->rules, $context, $now($input));
        $decision = Evaluator::refilter($plan, $context, GatewayFacts::fromArray($input['facts']));

        return $summary($decision, $expected($test), $merged);
    },
    'routing.refilter' => function (array $input, stdClass $objects, mixed $test) use ($expected, $layers, $summary, $now) {
        $want = $expected($test);
        $merged = Merger::merge($layers($input, $objects));
        $context = RoutingContext::fromSpec($input['context']);
        // The snapshot is stored as JSON and read back.
        $snapshot = Plan::fromJson(Evaluator::plan($merged->rules, $context, $now($input))->toJson());

        return [
            'at_snapshot' => $summary(Evaluator::refilter($snapshot, $context, GatewayFacts::fromArray($input['facts_at_snapshot'])), $want->at_snapshot),
            'after' => $summary(Evaluator::refilter($snapshot, $context, GatewayFacts::fromArray($input['facts'])), $want->after),
        ];
    },
    'routing.merge' => function (array $input, stdClass $objects, mixed $test) use ($expected, $layers) {
        $want = $expected($test);
        $merged = Merger::merge($layers($input, $objects));
        $out = [];
        if (property_exists($want, 'order')) {
            $out['order'] = array_map(fn ($rule) => $rule->rule->id, $merged->rules->rules);
        }
        if (property_exists($want, 'gateways')) {
            $out['gateways'] = new stdClass;
            foreach (array_keys(get_object_vars($want->gateways)) as $id) {
                $gateways = [];
                foreach ($merged->rules->rules as $rule) {
                    if ($rule->rule->id === (string) $id) {
                        $gateways = array_map(fn ($entry) => $entry->gateway, $rule->rule->then->gateways);
                        break;
                    }
                }
                $out['gateways']->{$id} = $gateways;
            }
        }
        if (property_exists($want, 'diagnostics')) {
            $out['diagnostics'] = $merged->codes();
        }
        if (property_exists($want, 'canonical')) {
            $out['canonical'] = $merged->rules->canonicalJson();
        }
        if (property_exists($want, 'rules_hash')) {
            $out['rules_hash'] = $merged->rules->hash();
        }

        return $out;
    },
    'routing.validate' => function (array $input, stdClass $objects) use ($layers) {
        $facts = GatewayFacts::fromArray($input['facts']);
        $fx = $input['fx_available'] === true;
        if (property_exists($objects, 'document')) {
            $report = Validator::validateJson($objects->document, $facts, $fx);
        } else {
            $merged = Merger::merge($layers($input, $objects));
            $report = Validator::validate($merged->rules, $facts, $fx);
            array_push($report->warnings, ...$merged->diagnostics);
        }

        return ['errors' => $report->errorCodes(), 'warnings' => $report->warningCodes()];
    },
    'routing.resolve_country' => function (array $input) {
        $context = ['amount' => ['minor' => '100', 'currency' => 'EGP'], 'country_signals' => $input['signals']];
        if (array_key_exists('precedence', $input)) {
            $context['country_precedence'] = $input['precedence'];
        }
        $resolution = RoutingContext::fromSpec($context)->resolveCountry();

        return [
            'value' => $resolution->value,
            'source' => $resolution->source?->value,
            'ip_anonymous' => $resolution->ipAnonymous,
        ];
    },
];
