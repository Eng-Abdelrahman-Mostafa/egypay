<?php

declare(strict_types=1);

namespace Egypay\Routing;

/**
 * A rule while layers are merged.
 *
 * @internal
 */
final class MergeSlot
{
    public function __construct(
        public Rule $rule,
        public bool $locked,
        public int $sourceOrder,
        public int $position,
        public string $source,
        public bool $tenant,
    ) {}
}
