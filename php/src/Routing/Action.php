<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** What a rule does: a route's gateways, or a constraint's narrowing. */
final class Action
{
    /**
     * @param  list<RouteEntry>  $gateways  route: the ordered gateways
     * @param  list<string>  $deny  constrain: gateways removed
     * @param  list<string>  $allowOnly  constrain: only these gateways remain
     * @param  list<string>|null  $methods  constrain: method allow-list
     * @param  list<string>  $denyMethods  constrain: methods removed
     * @param  list<SurchargeSpec>|null  $surcharge  constrain: replaces the fee schedule's surcharges
     * @param  list<string>  $tags  labels copied into the decision
     */
    public function __construct(
        public array $gateways = [],
        public ?Fallback $fallback = null,
        public ?Picker $picker = null,
        public ?CurrencyChoice $currency = null,
        public array $deny = [],
        public array $allowOnly = [],
        public ?array $methods = null,
        public array $denyMethods = [],
        public ?array $surcharge = null,
        public bool $countrySensitive = false,
        public ?string $markupBps = null,
        public array $tags = [],
    ) {}

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, [
            'gateways', 'fallback', 'picker', 'currency', 'deny', 'allow_only', 'methods',
            'deny_methods', 'surcharge', 'country_sensitive', 'markup_bps', 'tags',
        ]);
        $gateways = [];
        if (array_key_exists('gateways', $fields)) {
            foreach (Decoder::list($fields['gateways'], "{$what}.gateways") as $index => $entry) {
                $gateways[] = RouteEntry::decode($entry, "{$what}.gateways[{$index}]");
            }
        }
        $surcharge = null;
        if (isset($fields['surcharge'])) {
            $surcharge = [];
            foreach (Decoder::list($fields['surcharge'], "{$what}.surcharge") as $index => $spec) {
                $surcharge[] = SurchargeSpec::decode($spec, "{$what}.surcharge[{$index}]");
            }
        }

        return new self(
            $gateways,
            isset($fields['fallback']) ? self::enum(Fallback::class, $fields['fallback'], "{$what}.fallback") : null,
            isset($fields['picker']) ? self::enum(Picker::class, $fields['picker'], "{$what}.picker") : null,
            isset($fields['currency']) ? CurrencyChoice::decode($fields['currency'], "{$what}.currency") : null,
            Decoder::defaultStrings($fields, 'deny', $what),
            Decoder::defaultStrings($fields, 'allow_only', $what),
            Decoder::optionalStrings($fields, 'methods', $what),
            Decoder::defaultStrings($fields, 'deny_methods', $what),
            $surcharge,
            Decoder::bool($fields, 'country_sensitive', false, $what),
            Decoder::optionalString($fields, 'markup_bps', $what),
            Decoder::defaultStrings($fields, 'tags', $what),
        );
    }

    /**
     * @template T of \BackedEnum
     *
     * @param  class-string<T>  $enum
     * @return T
     */
    public static function enum(string $enum, mixed $value, string $what): mixed
    {
        $case = is_string($value) ? $enum::tryFrom($value) : null;
        if ($case === null) {
            throw Decoder::fail("{$what}: unknown variant ".json_encode($value));
        }

        return $case;
    }

    /** The FX markup in basis points, when set and well-formed. */
    public function markup(): ?int
    {
        return $this->markupBps === null ? null : Decoder::parseU32($this->markupBps);
    }

    public function toValue(): stdClass
    {
        $out = [];
        if ($this->gateways !== []) {
            $out['gateways'] = array_map(fn (RouteEntry $entry) => $entry->toValue(), $this->gateways);
        }
        if ($this->fallback !== null) {
            $out['fallback'] = $this->fallback->value;
        }
        if ($this->picker !== null) {
            $out['picker'] = $this->picker->value;
        }
        if ($this->currency !== null) {
            $out['currency'] = $this->currency->value;
        }
        if ($this->deny !== []) {
            $out['deny'] = $this->deny;
        }
        if ($this->allowOnly !== []) {
            $out['allow_only'] = $this->allowOnly;
        }
        if ($this->methods !== null) {
            $out['methods'] = $this->methods;
        }
        if ($this->denyMethods !== []) {
            $out['deny_methods'] = $this->denyMethods;
        }
        if ($this->surcharge !== null) {
            $out['surcharge'] = array_map(fn (SurchargeSpec $spec) => $spec->toValue(), $this->surcharge);
        }
        if ($this->countrySensitive) {
            $out['country_sensitive'] = true;
        }
        if ($this->markupBps !== null) {
            $out['markup_bps'] = $this->markupBps;
        }
        if ($this->tags !== []) {
            $out['tags'] = $this->tags;
        }

        return (object) $out;
    }
}
