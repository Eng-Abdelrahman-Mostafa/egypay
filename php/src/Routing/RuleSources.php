<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Tenancy\Owner;

/** The application's rule sources, in order (later sources replace earlier ones' rules by id). */
final class RuleSources
{
    /** @param  list<RuleSource>  $sources */
    public function __construct(private array $sources = []) {}

    /** Add a source after the existing ones. */
    public function with(RuleSource $source): self
    {
        $this->sources[] = $source;

        return $this;
    }

    public function isEmpty(): bool
    {
        return $this->sources === [];
    }

    /**
     * Every layer for `$owner`: the central layers of every source, then (for a tenant) the
     * tenant's.
     *
     * @return list<RuleLayer>
     */
    public function layers(Owner $owner): array
    {
        $layers = [];
        foreach ($this->sources as $source) {
            array_push($layers, ...$source->layers(Owner::central()));
        }
        if (! $owner->isCentral()) {
            foreach ($this->sources as $source) {
                array_push($layers, ...$source->layers($owner));
            }
        }

        return $layers;
    }

    /** The merged rules of `$owner`. */
    public function merge(Owner $owner): MergeResult
    {
        return Merger::merge($this->layers($owner));
    }
}
