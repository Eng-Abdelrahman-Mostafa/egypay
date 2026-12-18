<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use stdClass;

/**
 * Steps 1–3 of an evaluation (the rules matched against the context): what is stored on an
 * intent and refiltered with the facts of the moment whenever it is used.
 */
final class Plan
{
    /**
     * @param  list<string>  $constraints  matched constraint ids, in evaluation order
     * @param  array<string, string>  $deny  denied gateways, with the first constraint that denied them
     * @param  list<string>|null  $allowOnly  the intersection of `allow_only` lists (null: none)
     * @param  list<string>|null  $allowMethods  the intersection of method allow-lists
     * @param  list<string>  $denyMethods  the union of `deny_methods`
     * @param  array{0: CurrencyChoice, 1: string}|null  $forcedCurrency  a currency forced by a constraint, with its id
     * @param  list<SurchargeSpec>|null  $surcharge  the first matching constraint's surcharge override
     * @param  list<string>  $tags
     * @param  list<TraceStep>  $steps
     */
    public function __construct(
        public string $rulesHash,
        public bool $legacy,
        public RouteSource $route,
        public DefaultRoute $default,
        public array $constraints = [],
        public array $deny = [],
        public ?array $allowOnly = null,
        public ?array $allowMethods = null,
        public array $denyMethods = [],
        public ?array $forcedCurrency = null,
        public ?array $surcharge = null,
        public ?int $markupBps = null,
        public bool $countrySensitive = false,
        public array $tags = [],
        public CountryResolution $country = new CountryResolution,
        public stdClass $context = new stdClass,
        public array $steps = [],
    ) {}

    /**
     * Every presentment currency the plan names explicitly (not `base`, not `local`).
     *
     * @return list<string>
     */
    public function fixedCurrencies(): array
    {
        $out = [];
        if ($this->forcedCurrency !== null && $this->forcedCurrency[0]->isCode()) {
            $out[] = $this->forcedCurrency[0]->value;
        }
        if (! $this->route->isDefault()) {
            if ($this->route->currency?->isCode()) {
                $out[] = $this->route->currency->value;
            }
            foreach ($this->route->gateways as $entry) {
                if ($entry->currency?->isCode()) {
                    $out[] = $entry->currency->value;
                }
                if ($entry->currencyFallback !== null) {
                    $out[] = strtoupper($entry->currencyFallback);
                }
            }
        }
        foreach ($this->default->gateways as $entry) {
            if ($entry->currency?->isCode()) {
                $out[] = $entry->currency->value;
            }
        }

        return AttrValue::sorted($out);
    }

    /** @return array<string, mixed> the stored shape */
    public function toArray(): array
    {
        return [
            'rules_hash' => $this->rulesHash,
            'legacy' => $this->legacy,
            'route' => $this->route->toArray(),
            'default' => $this->default->toValue(),
            'constraints' => $this->constraints,
            'deny' => $this->deny === [] ? new stdClass : $this->deny,
            'allow_only' => $this->allowOnly,
            'allow_methods' => $this->allowMethods,
            'deny_methods' => $this->denyMethods,
            'forced_currency' => $this->forcedCurrency === null ? null : [$this->forcedCurrency[0]->value, $this->forcedCurrency[1]],
            'surcharge' => $this->surcharge === null ? null : array_map(fn (SurchargeSpec $spec) => $spec->toValue(), $this->surcharge),
            'markup_bps' => $this->markupBps,
            'country_sensitive' => $this->countrySensitive,
            'tags' => $this->tags,
            'country' => $this->country->toArray(),
            'context' => $this->context,
            'steps' => array_map(fn (TraceStep $step) => $step->toArray(), $this->steps),
        ];
    }

    public function toJson(): string
    {
        return Json::encode($this->toArray());
    }

    /**
     * Read a stored plan back.
     *
     * @param  array<string, mixed>  $value
     *
     * @throws EgypayException `config` when it is malformed
     */
    public static function fromArray(array $value): self
    {
        $strings = fn (mixed $list) => is_array($list) ? array_values(array_map('strval', $list)) : [];
        $optionalStrings = fn (mixed $list) => is_array($list) ? array_values(array_map('strval', $list)) : null;
        $forced = null;
        if (is_array($value['forced_currency'] ?? null) && count($value['forced_currency']) === 2) {
            $forced = [CurrencyChoice::decode($value['forced_currency'][0], 'forced_currency'), (string) $value['forced_currency'][1]];
        }
        $surcharge = null;
        if (is_array($value['surcharge'] ?? null)) {
            $surcharge = [];
            foreach (array_values($value['surcharge']) as $index => $spec) {
                $surcharge[] = SurchargeSpec::decode(Decoder::value($spec), "surcharge[{$index}]");
            }
        }
        $deny = [];
        foreach ((array) ($value['deny'] ?? []) as $gateway => $rule) {
            $deny[(string) $gateway] = (string) $rule;
        }
        $context = Decoder::value($value['context'] ?? new stdClass);

        return new self(
            (string) ($value['rules_hash'] ?? ''),
            ($value['legacy'] ?? false) === true,
            RouteSource::fromValue($value['route'] ?? ['type' => 'default']),
            DefaultRoute::decode(Decoder::value($value['default'] ?? []), 'default'),
            $strings($value['constraints'] ?? []),
            $deny,
            $optionalStrings($value['allow_only'] ?? null),
            $optionalStrings($value['allow_methods'] ?? null),
            $strings($value['deny_methods'] ?? []),
            $forced,
            $surcharge,
            is_int($value['markup_bps'] ?? null) ? $value['markup_bps'] : null,
            ($value['country_sensitive'] ?? false) === true,
            $strings($value['tags'] ?? []),
            CountryResolution::fromArray((array) ($value['country'] ?? [])),
            $context instanceof stdClass ? $context : new stdClass,
            array_map(fn (mixed $step) => TraceStep::fromArray((array) $step), array_values((array) ($value['steps'] ?? []))),
        );
    }

    /** @throws EgypayException `config` */
    public static function fromJson(string $text): self
    {
        $value = Json::tryDecode($text);
        if (! is_array($value)) {
            throw EgypayException::config('the stored routing plan is not a JSON object');
        }

        return self::fromArray($value);
    }
}
