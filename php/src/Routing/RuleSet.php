<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use JsonException;
use stdClass;

/**
 * A rule document: `route` and `constrain` rules (and tenant patches) plus the default route
 * (`spec/schemas/routing-rule-set.schema.json`).
 */
final class RuleSet
{
    /** @param  list<Rule|RulePatch>  $rules  in source order */
    public function __construct(
        public array $rules = [],
        public ?DefaultRoute $default = null,
        public string $version = '1',
    ) {}

    /** Build a rule set in code. */
    public static function builder(): RuleSetBuilder
    {
        return new RuleSetBuilder;
    }

    /**
     * Parse JSON text and check its shape.
     *
     * @throws EgypayException `config` when it doesn't match the schema
     */
    public static function fromJson(string $text): self
    {
        try {
            $value = Json::decodeObjects($text);
        } catch (JsonException $error) {
            throw Decoder::fail($error->getMessage());
        }

        return self::fromValue($value);
    }

    /**
     * Parse a decoded document (objects as `stdClass`, or PHP arrays) and check its shape.
     *
     * @throws EgypayException `config` when it doesn't match the schema
     */
    public static function fromValue(mixed $value): self
    {
        $set = self::decode($value);
        $set->checkShape();

        return $set;
    }

    /**
     * Read the document's types only (no shape checks such as the version or rule ids).
     *
     * @throws EgypayException `config` when a field is missing, unknown or mistyped
     */
    public static function decode(mixed $value): self
    {
        $value = Decoder::value($value);
        $fields = Decoder::object($value, 'the rule set', ['version', 'rules', 'default']);
        $version = Decoder::string(Decoder::required($fields, 'version', 'the rule set'), 'version');
        $rules = [];
        foreach (Decoder::list(Decoder::required($fields, 'rules', 'the rule set'), 'rules') as $index => $entry) {
            $rules[] = self::entry($entry, "rules[{$index}]");
        }
        $default = isset($fields['default']) ? DefaultRoute::decode($fields['default'], 'default') : null;

        return new self($rules, $default, $version);
    }

    /** A rule, or a patch when the object holds only `id` / `enabled`. */
    public static function entry(mixed $value, string $what): Rule|RulePatch
    {
        $value = Decoder::value($value);
        if ($value instanceof stdClass || $value === []) {
            $keys = array_map('strval', array_keys(get_object_vars((object) $value)));
            if (array_diff($keys, ['id', 'enabled']) === []) {
                return RulePatch::decode($value, $what);
            }
        }

        return Rule::decode($value, $what);
    }

    /**
     * The full rules (patches excluded).
     *
     * @return list<Rule>
     */
    public function fullRules(): array
    {
        return array_values(array_filter($this->rules, fn (Rule|RulePatch $entry) => $entry instanceof Rule));
    }

    /** @throws EgypayException `config` */
    public function checkShape(): void
    {
        if ($this->version !== '1') {
            throw EgypayException::config("routing rules version `{$this->version}` is not supported (expected \"1\")");
        }
        foreach ($this->fullRules() as $rule) {
            $rule->checkShape();
        }
        if ($this->default !== null && $this->default->use === DefaultUse::Gateways && $this->default->gateways === []) {
            throw EgypayException::config('a `default` with `use: gateways` needs `gateways`');
        }
    }

    /** The document as JSON values (the serialized shape). */
    public function toValue(): stdClass
    {
        $out = [
            'version' => $this->version,
            'rules' => array_map(fn (Rule|RulePatch $entry) => $entry->toValue(), $this->rules),
        ];
        if ($this->default !== null) {
            $out['default'] = $this->default->toValue();
        }

        return (object) $out;
    }

    public function toJson(): string
    {
        return Json::encode($this->toValue());
    }
}
