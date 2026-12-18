<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Tenancy\Owner;

/** Rules set in code, per owner. */
final class StaticRules implements RuleSource
{
    private ?RuleSet $central = null;

    private bool $centralLocked = false;

    /** @var list<array{0: string, 1: RuleSet}> */
    private array $tenants = [];

    /** The central rules (`$locked`: every one locked). */
    public function central(RuleSet $rules, bool $locked = false): self
    {
        $this->central = $rules;
        $this->centralLocked = $locked;

        return $this;
    }

    /** A tenant's rules. */
    public function tenant(string|int $tenant, RuleSet $rules): self
    {
        $this->tenants[] = [(string) $tenant, $rules];

        return $this;
    }

    public function layers(Owner $owner): array
    {
        if ($owner->isCentral()) {
            if ($this->central === null) {
                return [];
            }
            $layer = RuleLayer::central('code', $this->central);

            return [$this->centralLocked ? $layer->lock() : $layer];
        }
        $layers = [];
        foreach ($this->tenants as [$tenant, $rules]) {
            if ($tenant === $owner->key) {
                $layers[] = RuleLayer::tenant('code', $rules);
            }
        }

        return $layers;
    }

    public function name(): string
    {
        return 'code';
    }
}
