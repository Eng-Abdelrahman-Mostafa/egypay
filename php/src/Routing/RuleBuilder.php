<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Builds one rule for {@see RuleSetBuilder}. */
final class RuleBuilder
{
    public function __construct(private readonly Rule $rule) {}

    /** Higher runs first. */
    public function priority(int $priority): self
    {
        $this->rule->priority = $priority;

        return $this;
    }

    /** The condition. */
    public function when(Condition $condition): self
    {
        $this->rule->when = $condition;

        return $this;
    }

    /** A description. */
    public function description(string $description): self
    {
        $this->rule->description = $description;

        return $this;
    }

    /** Lock it (central rules only). */
    public function locked(): self
    {
        $this->rule->locked = true;

        return $this;
    }

    /**
     * Add a gateway to a route.
     *
     * @param  (callable(RouteEntry): RouteEntry)|null  $build
     */
    public function gateway(string $gateway, ?callable $build = null): self
    {
        $entry = RouteEntry::new($gateway);
        $this->rule->then->gateways[] = $build === null ? $entry : $build($entry);

        return $this;
    }

    /** The fallback of a route. */
    public function fallback(Fallback $fallback): self
    {
        $this->rule->then->fallback = $fallback;

        return $this;
    }

    /** The picker of a route. */
    public function picker(Picker $picker): self
    {
        $this->rule->then->picker = $picker;

        return $this;
    }

    /** The currency (`base`, `local` or an ISO code): a route's default, or forced by a constraint. */
    public function currency(string $currency): self
    {
        $this->rule->then->currency = CurrencyChoice::parse($currency);

        return $this;
    }

    /** @param  iterable<string>  $gateways  removed */
    public function deny(iterable $gateways): self
    {
        $this->rule->then->deny = self::strings($gateways);

        return $this;
    }

    /** @param  iterable<string>  $gateways  the only ones kept */
    public function allowOnly(iterable $gateways): self
    {
        $this->rule->then->allowOnly = self::strings($gateways);

        return $this;
    }

    /** @param  iterable<string>  $methods  removed */
    public function denyMethods(iterable $methods): self
    {
        $this->rule->then->denyMethods = self::strings($methods);

        return $this;
    }

    /** @param  iterable<string>  $methods  the only ones allowed */
    public function methods(iterable $methods): self
    {
        $this->rule->then->methods = self::strings($methods);

        return $this;
    }

    /** An FX spread for this rule's conversions, in basis points. */
    public function markupBps(int $bps): self
    {
        $this->rule->then->markupBps = (string) $bps;

        return $this;
    }

    /** Flag a payer from another country for review. */
    public function countrySensitive(): self
    {
        $this->rule->then->countrySensitive = true;

        return $this;
    }

    /** @param  iterable<string>  $tags  added to the decision */
    public function tags(iterable $tags): self
    {
        $this->rule->then->tags = self::strings($tags);

        return $this;
    }

    /** The rule built. */
    public function rule(): Rule
    {
        return $this->rule;
    }

    /**
     * @param  iterable<string>  $values
     * @return list<string>
     */
    private static function strings(iterable $values): array
    {
        $list = [];
        foreach ($values as $value) {
            $list[] = (string) $value;
        }

        return $list;
    }
}
