<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The merged rules and what merging noticed. */
final class MergeResult
{
    /** @param  list<Diagnostic>  $diagnostics */
    public function __construct(
        public readonly MergedRules $rules,
        public readonly array $diagnostics = [],
    ) {}

    /** @return list<string> */
    public function codes(): array
    {
        return array_map(fn (Diagnostic $diagnostic) => $diagnostic->code, $this->diagnostics);
    }
}
