<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** A minimum and/or maximum in one currency (minor units as decimal strings). */
final class Limit
{
    public function __construct(
        public readonly ?string $minMinor = null,
        public readonly ?string $maxMinor = null,
    ) {}

    public static function of(?int $min, ?int $max): self
    {
        return new self($min === null ? null : (string) $min, $max === null ? null : (string) $max);
    }

    public function min(): ?int
    {
        return $this->minMinor === null ? null : Decoder::parseInt($this->minMinor);
    }

    public function max(): ?int
    {
        return $this->maxMinor === null ? null : Decoder::parseInt($this->maxMinor);
    }

    /** The stricter of two limits. */
    public function stricter(self $other): self
    {
        $min = $this->min() !== null && $other->min() !== null ? max($this->min(), $other->min()) : ($this->min() ?? $other->min());
        $max = $this->max() !== null && $other->max() !== null ? min($this->max(), $other->max()) : ($this->max() ?? $other->max());

        return self::of($min, $max);
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(
            is_string($value['min_minor'] ?? null) ? $value['min_minor'] : null,
            is_string($value['max_minor'] ?? null) ? $value['max_minor'] : null,
        );
    }

    /** @return array<string, string> */
    public function toArray(): array
    {
        return array_filter(['min_minor' => $this->minMinor, 'max_minor' => $this->maxMinor], fn (?string $v) => $v !== null);
    }
}
