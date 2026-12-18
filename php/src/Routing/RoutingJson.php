<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The JSON shapes of routing results shown to people: decisions, merged rules and reports. */
final class RoutingJson
{
    /** @return array<string, mixed> every field of the decision */
    public static function decision(Decision $decision): array
    {
        return [
            'rules_hash' => $decision->rulesHash,
            'route_rule' => $decision->routeRule,
            'constraints' => $decision->constraints,
            'candidates' => array_map(fn (Candidate $candidate) => $candidate->toArray(), $decision->candidates),
            'dropped' => array_map(fn (Candidate $candidate) => $candidate->toArray(), $decision->dropped),
            'fallback_used' => $decision->fallbackUsed,
            'error' => $decision->error,
            'country_sensitive' => $decision->countrySensitive,
            'tags' => $decision->tags,
            'country' => $decision->country->toArray(),
            'context' => $decision->context,
            'steps' => array_map(fn (TraceStep $step) => $step->toArray(), $decision->steps),
            'legacy' => $decision->legacy,
        ];
    }

    /** @return array<string, mixed> the rules in evaluation order with where each came from, and the default */
    public static function mergedRules(MergedRules $rules): array
    {
        return [
            'rules' => array_map(fn (MergedRule $merged) => [
                'rule' => $merged->rule->toValue(),
                'layer_rank' => $merged->layerRank,
                'source_order' => $merged->sourceOrder,
                'position' => $merged->position,
                'source' => $merged->source,
            ], $rules->rules),
            'default' => $rules->default->toValue(),
        ];
    }

    /** @return array<string, mixed> */
    public static function report(Report $report): array
    {
        return ['ok' => $report->isOk()] + $report->toArray();
    }
}
