<?php

declare(strict_types=1);

namespace Egypay\Routing;

/**
 * Layering: central and tenant rules merged into one ordered list.
 *
 * 1. Central rules, every source: later sources replace earlier ones by id.
 * 2. The tenant's rules replace unlocked central rules of the same id, or switch them off with
 *    a patch; a tenant rule naming a locked central rule is ignored (`locked_override_ignored`).
 * 3. Order: (layer, -priority, source order, position), layer 0 = central locked, 1 = tenant,
 *    2 = central unlocked.
 *
 * A central layer locked as a whole locks every rule in it and keeps tenants from adding rules.
 */
final class Merger
{
    /**
     * Merge layers (in source order).
     *
     * @param  list<RuleLayer>  $layers
     */
    public static function merge(array $layers): MergeResult
    {
        $diagnostics = [];
        /** @var array<string, MergeSlot> $slots */
        $slots = [];
        $order = [];
        $centralDefault = null;
        $tenantDefault = null;
        $centralLocked = false;
        foreach (array_values($layers) as $sourceOrder => $layer) {
            if ($layer->owner !== LayerOwner::Central) {
                continue;
            }
            $centralLocked = $centralLocked || $layer->locked;
            if ($layer->rules->default !== null) {
                $centralDefault = $layer->rules->default;
            }
            foreach ($layer->rules->rules as $position => $entry) {
                if ($entry instanceof RulePatch) {
                    if (isset($slots[$entry->id])) {
                        $slots[$entry->id]->rule->enabled = $entry->enabled;
                    }

                    continue;
                }
                if (! isset($slots[$entry->id])) {
                    $order[] = $entry->id;
                }
                $slots[$entry->id] = new MergeSlot(clone $entry, $entry->locked || $layer->locked, $sourceOrder, $position, $layer->source, false);
            }
        }
        foreach (array_values($layers) as $sourceOrder => $layer) {
            if ($layer->owner !== LayerOwner::Tenant) {
                continue;
            }
            if ($layer->rules->default !== null && ! $centralLocked) {
                $tenantDefault = $layer->rules->default;
            }
            foreach ($layer->rules->rules as $position => $entry) {
                $id = $entry->id;
                if (isset($slots[$id]) && $slots[$id]->locked && ! $slots[$id]->tenant) {
                    $diagnostics[] = new Diagnostic('locked_override_ignored', $id, "rule `{$id}` is locked centrally; the tenant's version is ignored");

                    continue;
                }
                if ($centralLocked) {
                    $diagnostics[] = new Diagnostic('locked_override_ignored', $id, "the central rules are locked; tenants can't add rules");

                    continue;
                }
                if ($entry instanceof RulePatch) {
                    if (isset($slots[$id])) {
                        $slots[$id]->rule->enabled = $entry->enabled;
                    }

                    continue;
                }
                if (! isset($slots[$id])) {
                    $order[] = $id;
                }
                $rule = clone $entry;
                // `locked` means something on central rules only.
                $rule->locked = false;
                $slots[$id] = new MergeSlot($rule, false, $sourceOrder, $position, $layer->source, true);
            }
        }
        $rules = [];
        foreach ($order as $id) {
            $slot = $slots[$id];
            $rank = $slot->tenant ? 1 : ($slot->locked ? 0 : 2);
            $rule = $slot->rule;
            if (! $slot->tenant) {
                $rule->locked = $slot->locked;
            }
            $rules[] = new MergedRule($rule, $rank, $slot->sourceOrder, $slot->position, $slot->source);
        }
        usort($rules, fn (MergedRule $a, MergedRule $b) => [$a->layerRank, $b->rule->priority, $a->sourceOrder, $a->position]
            <=> [$b->layerRank, $a->rule->priority, $b->sourceOrder, $b->position]);

        return new MergeResult(new MergedRules($rules, $tenantDefault ?? $centralDefault ?? new DefaultRoute), $diagnostics);
    }

    /** A single rule set as the only (central) layer. */
    public static function single(RuleSet $rules): MergedRules
    {
        return self::merge([RuleLayer::central('code', $rules)])->rules;
    }
}
