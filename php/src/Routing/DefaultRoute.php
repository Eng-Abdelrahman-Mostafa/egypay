<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** What happens when no route rule matches. */
final class DefaultRoute
{
    /** @param  list<RouteEntry>  $gateways  with `use: gateways` */
    public function __construct(
        public DefaultUse $use = DefaultUse::SettingsRoute,
        public array $gateways = [],
        public ?Picker $picker = null,
    ) {}

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['use', 'gateways', 'picker']);
        $gateways = [];
        if (array_key_exists('gateways', $fields)) {
            foreach (Decoder::list($fields['gateways'], "{$what}.gateways") as $index => $entry) {
                $gateways[] = RouteEntry::decode($entry, "{$what}.gateways[{$index}]");
            }
        }

        return new self(
            array_key_exists('use', $fields) ? Action::enum(DefaultUse::class, $fields['use'], "{$what}.use") : DefaultUse::SettingsRoute,
            $gateways,
            isset($fields['picker']) ? Action::enum(Picker::class, $fields['picker'], "{$what}.picker") : null,
        );
    }

    public function toValue(): stdClass
    {
        $out = ['use' => $this->use->value];
        if ($this->gateways !== []) {
            $out['gateways'] = array_map(fn (RouteEntry $entry) => $entry->toValue(), $this->gateways);
        }
        if ($this->picker !== null) {
            $out['picker'] = $this->picker->value;
        }

        return (object) $out;
    }
}
