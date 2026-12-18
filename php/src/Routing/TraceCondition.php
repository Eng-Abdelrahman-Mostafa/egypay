<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** One condition's outcome, for the trace (no actual value for `customer.id` and `metadata.*`). */
final class TraceCondition
{
    public function __construct(
        public readonly string $attr,
        public readonly string $op,
        public readonly mixed $actual,
        public readonly bool $result,
    ) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        $out = ['attr' => $this->attr, 'op' => $this->op];
        if ($this->actual !== null) {
            $out['actual'] = $this->actual;
        }
        $out['result'] = $this->result;

        return $out;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self((string) ($value['attr'] ?? ''), (string) ($value['op'] ?? ''), $value['actual'] ?? null, ($value['result'] ?? false) === true);
    }
}
