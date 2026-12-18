<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Builds a leaf condition on one context attribute: `AttrBuilder::of('customer.country')->eq('EG')`. */
final class AttrBuilder
{
    public function __construct(private readonly string $attr) {}

    /** Start a leaf condition on `$attribute`. */
    public static function of(string $attribute): self
    {
        return new self($attribute);
    }

    /** Equal to a string. */
    public function eq(string $value): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Eq, $value));
    }

    /** Equal to a boolean. */
    public function is(bool $value): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Eq, $value));
    }

    /** Present and not equal. */
    public function ne(string $value): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Ne, $value));
    }

    /** @param  iterable<string>  $values  one of them */
    public function oneOf(iterable $values): Condition
    {
        return $this->withValues(Op::In, $values);
    }

    /** @param  iterable<string>  $values  present and none of them */
    public function notIn(iterable $values): Condition
    {
        return $this->withValues(Op::NotIn, $values);
    }

    /** @param  iterable<string>  $values  a set sharing an element with them */
    public function intersects(iterable $values): Condition
    {
        return $this->withValues(Op::Intersects, $values);
    }

    /** `min ≤ amount < max` (either bound optional; same currency only). */
    public function between(?MoneySpec $min, ?MoneySpec $max): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Between, min: $min, max: $max));
    }

    /** Has a value. */
    public function exists(): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Exists));
    }

    /** Has no value. */
    public function missing(): Condition
    {
        return Condition::leaf(new Leaf($this->attr, Op::Missing));
    }

    /** @param  iterable<string>  $values */
    private function withValues(Op $op, iterable $values): Condition
    {
        $list = [];
        foreach ($values as $value) {
            $list[] = (string) $value;
        }

        return Condition::leaf(new Leaf($this->attr, $op, values: $list));
    }
}
