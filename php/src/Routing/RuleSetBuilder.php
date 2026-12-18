<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;

/**
 * Builds a {@see RuleSet} in code.
 *
 * ```php
 * $rules = RuleSet::builder()
 *     ->route('egypt-local', fn (RuleBuilder $rule) => $rule->priority(100)
 *         ->when(Condition::attr('customer.country')->eq('EG'))
 *         ->gateway('paymob', fn (RouteEntry $entry) => $entry->methods(['card', 'wallet']))
 *         ->gateway('fawry'))
 *     ->constrain('no-bnpl-for-top-ups', fn (RuleBuilder $rule) => $rule
 *         ->when(Condition::attr('purpose')->eq('top_up'))->denyMethods(['bnpl']))
 *     ->build();
 * ```
 */
final class RuleSetBuilder
{
    /** @var list<Rule> */
    private array $rules = [];

    private ?DefaultRoute $default = null;

    /** @param  callable(RuleBuilder): RuleBuilder  $build */
    public function route(string $id, callable $build): self
    {
        $this->rules[] = $build(new RuleBuilder(Rule::route($id)))->rule();

        return $this;
    }

    /** @param  callable(RuleBuilder): RuleBuilder  $build */
    public function constrain(string $id, callable $build): self
    {
        $this->rules[] = $build(new RuleBuilder(Rule::constrain($id)))->rule();

        return $this;
    }

    /** Add a rule as it is. */
    public function rule(Rule $rule): self
    {
        $this->rules[] = $rule;

        return $this;
    }

    /** Set the default route. */
    public function defaultRoute(DefaultRoute $default): self
    {
        $this->default = $default;

        return $this;
    }

    /**
     * The rule set, its shape checked.
     *
     * @throws EgypayException `config` when a rule is malformed
     */
    public function build(): RuleSet
    {
        $set = new RuleSet($this->rules, $this->default);
        $set->checkShape();

        return $set;
    }
}
