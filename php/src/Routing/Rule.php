<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use stdClass;

/** One routing rule. */
final class Rule
{
    public function __construct(
        public string $id,
        public RuleKind $kind,
        public Action $then = new Action,
        public ?Condition $when = null,
        public int $priority = 0,
        public bool $enabled = true,
        public bool $locked = false,
        public ?string $description = null,
    ) {}

    public static function route(string $id): self
    {
        return new self($id, RuleKind::Route);
    }

    public static function constrain(string $id): self
    {
        return new self($id, RuleKind::Constrain);
    }

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['id', 'description', 'kind', 'priority', 'enabled', 'locked', 'when', 'then']);
        $id = Decoder::string(Decoder::required($fields, 'id', $what), "{$what}.id");
        $what = "rule `{$id}`";

        return new self(
            $id,
            Action::enum(RuleKind::class, Decoder::required($fields, 'kind', $what), "{$what}.kind"),
            Action::decode(Decoder::required($fields, 'then', $what), "{$what}.then"),
            isset($fields['when']) ? Condition::decode($fields['when'], "{$what}.when") : null,
            array_key_exists('priority', $fields) ? self::priority($fields['priority'], $what) : 0,
            Decoder::bool($fields, 'enabled', true, $what),
            Decoder::bool($fields, 'locked', false, $what),
            Decoder::optionalString($fields, 'description', $what),
        );
    }

    /** An integer written as a string (numbers accepted). */
    private static function priority(mixed $value, string $what): int
    {
        if (is_int($value)) {
            return $value;
        }
        if (is_string($value)) {
            return Decoder::parseInt($value) ?? throw Decoder::fail("{$what}: `{$value}` is not an integer");
        }
        throw Decoder::fail("{$what}: priority must be an integer string");
    }

    /** The checks the schema expresses and the parse can't. */
    public function checkShape(): void
    {
        if (! self::isRuleId($this->id)) {
            throw EgypayException::config("routing rule id `{$this->id}` must match [a-z0-9][a-z0-9._-]{0,63}");
        }
        $then = $this->then;
        $names = array_merge(array_map(fn (RouteEntry $entry) => $entry->gateway, $then->gateways), $then->deny, $then->allowOnly);
        foreach ($names as $name) {
            if (! self::isGatewayName($name)) {
                throw EgypayException::config("rule `{$this->id}`: `{$name}` is not a gateway name");
            }
        }
        if ($this->kind === RuleKind::Route) {
            if ($then->gateways === []) {
                throw EgypayException::config("route rule `{$this->id}` needs `then.gateways`");
            }
            if ($then->deny !== [] || $then->allowOnly !== [] || $then->denyMethods !== [] || $then->surcharge !== null) {
                throw EgypayException::config("route rule `{$this->id}` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)");
            }
        } elseif ($then->gateways !== [] || $then->fallback !== null || $then->picker !== null) {
            throw EgypayException::config("constrain rule `{$this->id}` can't use gateways, fallback or picker (use a route rule)");
        }
        $this->when?->checkShape();
    }

    /** `[a-z0-9][a-z0-9._-]{0,63}`. */
    public static function isRuleId(string $id): bool
    {
        return preg_match('/^[a-z0-9][a-z0-9._-]{0,63}$/D', $id) === 1;
    }

    /** `[a-z0-9][a-z0-9_-]{0,63}`. */
    public static function isGatewayName(string $name): bool
    {
        return preg_match('/^[a-z0-9][a-z0-9_-]{0,63}$/D', $name) === 1;
    }

    public function toValue(): stdClass
    {
        $out = ['id' => $this->id];
        if ($this->description !== null) {
            $out['description'] = $this->description;
        }
        $out['kind'] = $this->kind->value;
        $out['priority'] = (string) $this->priority;
        $out['enabled'] = $this->enabled;
        $out['locked'] = $this->locked;
        if ($this->when !== null) {
            $out['when'] = $this->when->toValue();
        }
        $out['then'] = $this->then->toValue();

        return (object) $out;
    }
}
