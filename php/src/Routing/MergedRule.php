<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** A rule in the merged order. */
final class MergedRule
{
    /**
     * @param  int  $layerRank  0 = central locked, 1 = tenant, 2 = central unlocked
     * @param  int  $sourceOrder  the source's index in the layer list
     * @param  int  $position  the rule's index in its source
     */
    public function __construct(
        public readonly Rule $rule,
        public readonly int $layerRank,
        public readonly int $sourceOrder,
        public readonly int $position,
        public readonly string $source,
    ) {}
}
