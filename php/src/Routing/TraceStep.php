<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** One rule's outcome, for the trace. */
final class TraceStep
{
    /**
     * @param  string|null  $skipped  why it wasn't evaluated (`disabled`, `earlier_route_matched`)
     * @param  list<TraceCondition>  $conditions  the leaf conditions
     */
    public function __construct(
        public readonly string $rule,
        public readonly string $kind,
        public readonly bool $matched,
        public readonly ?string $skipped = null,
        public readonly array $conditions = [],
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        $out = ['rule' => $this->rule, 'kind' => $this->kind, 'matched' => $this->matched];
        if ($this->skipped !== null) {
            $out['skipped'] = $this->skipped;
        }
        if ($this->conditions !== []) {
            $out['conditions'] = array_map(fn (TraceCondition $condition) => $condition->toArray(), $this->conditions);
        }

        return $out;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(
            (string) ($value['rule'] ?? ''),
            (string) ($value['kind'] ?? ''),
            ($value['matched'] ?? false) === true,
            is_string($value['skipped'] ?? null) ? $value['skipped'] : null,
            array_map(fn (mixed $condition) => TraceCondition::fromArray((array) $condition), array_values((array) ($value['conditions'] ?? []))),
        );
    }
}
