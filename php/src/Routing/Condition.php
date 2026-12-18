<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** A condition tree: `all` (true when empty), `any` (false when empty), `not`, or a leaf. */
final class Condition
{
    public const ALL = 'all';

    public const ANY = 'any';

    public const NOT = 'not';

    public const LEAF = 'leaf';

    /** @param  list<Condition>  $children  the children of `all` / `any`, or the one child of `not` */
    private function __construct(
        public readonly string $type,
        public readonly array $children = [],
        public readonly ?Leaf $leaf = null,
    ) {}

    /** @param  list<Condition>  $children */
    public static function all(array $children): self
    {
        return new self(self::ALL, array_values($children));
    }

    /** @param  list<Condition>  $children */
    public static function any(array $children): self
    {
        return new self(self::ANY, array_values($children));
    }

    public static function not(self $child): self
    {
        return new self(self::NOT, [$child]);
    }

    /** Start a leaf condition on a context attribute: `Condition::attr('customer.country')->eq('EG')`. */
    public static function attr(string $attribute): AttrBuilder
    {
        return new AttrBuilder($attribute);
    }

    public static function leaf(Leaf $leaf): self
    {
        return new self(self::LEAF, [], $leaf);
    }

    public static function decode(mixed $value, string $what): self
    {
        if (! $value instanceof stdClass && $value !== []) {
            throw Decoder::fail("{$what}: a condition must be an object");
        }
        $fields = Decoder::object($value, $what);
        if (count($fields) === 1) {
            $key = array_key_first($fields);
            if ($key === self::ALL || $key === self::ANY) {
                $children = [];
                foreach (Decoder::list($fields[$key], "{$what}.{$key}") as $index => $child) {
                    $children[] = self::decode($child, "{$what}.{$key}[{$index}]");
                }

                return new self($key, $children);
            }
            if ($key === self::NOT) {
                return self::not(self::decode($fields[$key], "{$what}.not"));
            }
        }

        return self::leaf(Leaf::decode($value, $what));
    }

    /** The child of a `not`. */
    public function child(): self
    {
        return $this->children[0];
    }

    public function checkShape(): void
    {
        if ($this->leaf !== null) {
            $this->leaf->checkShape();

            return;
        }
        foreach ($this->children as $child) {
            $child->checkShape();
        }
    }

    public function toValue(): stdClass
    {
        return match ($this->type) {
            self::ALL, self::ANY => (object) [$this->type => array_map(fn (self $child) => $child->toValue(), $this->children)],
            self::NOT => (object) ['not' => $this->child()->toValue()],
            default => $this->leaf?->toValue() ?? new stdClass,
        };
    }
}
