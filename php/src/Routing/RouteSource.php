<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Where a plan's route comes from: a matched route rule, or the rule set's default (`$rule` null). */
final class RouteSource
{
    /** @param  list<RouteEntry>  $gateways */
    public function __construct(
        public readonly ?string $rule = null,
        public readonly array $gateways = [],
        public readonly ?CurrencyChoice $currency = null,
        public readonly Fallback $fallback = Fallback::None,
        public readonly Picker $picker = Picker::Listed,
    ) {}

    public function isDefault(): bool
    {
        return $this->rule === null;
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        if ($this->rule === null) {
            return ['type' => 'default'];
        }
        $out = [
            'type' => 'rule',
            'id' => $this->rule,
            'gateways' => array_map(fn (RouteEntry $entry) => $entry->toValue(), $this->gateways),
        ];
        if ($this->currency !== null) {
            $out['currency'] = $this->currency->value;
        }
        $out['fallback'] = $this->fallback->value;
        $out['picker'] = $this->picker->value;

        return $out;
    }

    public static function fromValue(mixed $value): self
    {
        $fields = Decoder::object(Decoder::value($value), 'the route');
        if (($fields['type'] ?? null) !== 'rule') {
            return new self;
        }
        $gateways = [];
        foreach (Decoder::list($fields['gateways'] ?? [], 'gateways') as $index => $entry) {
            $gateways[] = RouteEntry::decode($entry, "gateways[{$index}]");
        }

        return new self(
            Decoder::string($fields['id'] ?? null, 'id'),
            $gateways,
            isset($fields['currency']) ? CurrencyChoice::decode($fields['currency'], 'currency') : null,
            Action::enum(Fallback::class, $fields['fallback'] ?? null, 'fallback'),
            Action::enum(Picker::class, $fields['picker'] ?? null, 'picker'),
        );
    }
}
