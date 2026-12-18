<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Tenancy\Owner;

/**
 * A source of routing rules (code, configuration, settings, the `payment_routing_rules` table).
 * Every source returns the layers it holds for one owner; {@see Merger::merge()} combines the
 * central and the tenant layers.
 */
interface RuleSource
{
    /**
     * The layers this source holds for `$owner` (central rules for the central owner, the
     * tenant's own for a tenant); empty when it has none.
     *
     * @return list<RuleLayer>
     *
     * @throws EgypayException when stored rules can't be read: routing fails closed rather than ignoring them
     */
    public function layers(Owner $owner): array;

    /** A short name for traces and diagnostics (`code`, `config`, `settings`, `database`). */
    public function name(): string;
}
