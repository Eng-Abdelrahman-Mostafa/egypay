<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use stdClass;

/** A comparison of one context attribute. */
final class Leaf
{
    /**
     * @param  mixed  $value  for `eq` / `ne`: a string or a boolean (null: absent)
     * @param  list<string>|null  $values  for `in`, `not_in`, `intersects`, `disjoint`, `contains_all`
     * @param  list<string>|null  $days  for `time`: `mon` … `sun`
     */
    public function __construct(
        public string $attr,
        public Op $op = Op::Eq,
        public mixed $value = null,
        public ?array $values = null,
        public ?MoneySpec $min = null,
        public ?MoneySpec $max = null,
        public ?array $days = null,
        public ?string $from = null,
        public ?string $to = null,
        public ?string $tz = null,
    ) {}

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['attr', 'op', 'value', 'values', 'min', 'max', 'days', 'from', 'to', 'tz']);

        return new self(
            Decoder::string(Decoder::required($fields, 'attr', $what), "{$what}.attr"),
            Action::enum(Op::class, Decoder::required($fields, 'op', $what), "{$what}.op"),
            $fields['value'] ?? null,
            Decoder::optionalStrings($fields, 'values', $what),
            isset($fields['min']) ? MoneySpec::decode($fields['min'], "{$what}.min") : null,
            isset($fields['max']) ? MoneySpec::decode($fields['max'], "{$what}.max") : null,
            Decoder::optionalStrings($fields, 'days', $what),
            Decoder::optionalString($fields, 'from', $what),
            Decoder::optionalString($fields, 'to', $what),
            Decoder::optionalString($fields, 'tz', $what),
        );
    }

    /** The checks the schema expresses and the parse can't. */
    public function checkShape(): void
    {
        $bad = fn (string $what) => EgypayException::config("condition on `{$this->attr}` with `{$this->op->value}`: {$what}");
        switch ($this->op) {
            case Op::Eq:
            case Op::Ne:
                if (! is_string($this->value) && ! is_bool($this->value)) {
                    throw $bad('needs a string or boolean `value`');
                }
                break;
            case Op::In:
            case Op::NotIn:
            case Op::Intersects:
            case Op::Disjoint:
            case Op::ContainsAll:
                if ($this->values === null || $this->values === []) {
                    throw $bad('needs a non-empty `values`');
                }
                break;
            case Op::Between:
                if ($this->min === null && $this->max === null) {
                    throw $bad('needs `min` or `max`');
                }
                break;
            case Op::Time:
                if ($this->tz === null) {
                    throw $bad('needs `tz`');
                }
                if ($this->attr !== 'now') {
                    throw $bad('applies only to `now`');
                }
                break;
            default:
                break;
        }
    }

    public function toValue(): stdClass
    {
        $out = ['attr' => $this->attr, 'op' => $this->op->value];
        if ($this->value !== null) {
            $out['value'] = $this->value;
        }
        if ($this->values !== null) {
            $out['values'] = $this->values;
        }
        if ($this->min !== null) {
            $out['min'] = $this->min->toValue();
        }
        if ($this->max !== null) {
            $out['max'] = $this->max->toValue();
        }
        foreach (['days' => $this->days, 'from' => $this->from, 'to' => $this->to, 'tz' => $this->tz] as $key => $value) {
            if ($value !== null) {
                $out[$key] = $value;
            }
        }

        return (object) $out;
    }
}
