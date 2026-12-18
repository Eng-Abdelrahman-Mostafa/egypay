<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The merged, ordered rules of an owner and the default route. */
final class MergedRules
{
    /** @param  list<MergedRule>  $rules  in evaluation order */
    public function __construct(
        public readonly array $rules = [],
        public readonly DefaultRoute $default = new DefaultRoute,
    ) {}

    /** No rules and the settings route: routing behaves exactly as without rules. */
    public function isLegacy(): bool
    {
        return $this->rules === [] && $this->default->use === DefaultUse::SettingsRoute && $this->default->picker === null;
    }

    /** The merged rules as one rule set (export and display). */
    public function toRuleSet(): RuleSet
    {
        return new RuleSet(
            array_map(fn (MergedRule $merged) => $merged->rule, $this->rules),
            $this->default,
        );
    }

    /** The canonical JSON: keys sorted, no whitespace, every number as a string, defaults written out. */
    public function canonicalJson(): string
    {
        return Canonical::encode($this->toRuleSet()->toValue());
    }

    /** SHA-256 of the canonical JSON, hex. */
    public function hash(): string
    {
        return hash('sha256', $this->canonicalJson());
    }
}
