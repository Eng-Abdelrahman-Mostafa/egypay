<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Currency;
use stdClass;

/**
 * Everything evaluation needs to know when it runs: the owner's gateways, the rates (for a stored
 * intent: its locked quotes), FX settings, the settings route and the country → currency table.
 */
final class GatewayFacts
{
    /** @var array<string, string>|null */
    private static ?array $builtinCountryCurrency = null;

    /**
     * @param  array<string, GatewayFact>  $gateways  by config name
     * @param  list<FxRate>  $rates
     * @param  list<string>  $settingsRoute  the rule-less route (settings, env, else the default gateway)
     * @param  array<string, string>  $countryCurrency  country → currency (empty: the built-in table)
     */
    public function __construct(
        public array $gateways = [],
        public array $rates = [],
        public FxFacts $fx = new FxFacts,
        public array $settingsRoute = [],
        public array $countryCurrency = [],
    ) {
        ksort($this->gateways, SORT_STRING);
    }

    /** @param  array<string, mixed>  $value  the facts document (`gateways`, `rates`, `fx`, …) */
    public static function fromArray(array $value): self
    {
        $gateways = [];
        foreach ((array) ($value['gateways'] ?? []) as $name => $fact) {
            $gateways[(string) $name] = GatewayFact::fromArray((array) $fact);
        }
        $rates = [];
        foreach ((array) ($value['rates'] ?? []) as $rate) {
            $rates[] = FxRate::fromArray((array) $rate);
        }
        $countryCurrency = [];
        foreach ((array) ($value['country_currency'] ?? []) as $country => $currency) {
            $countryCurrency[(string) $country] = (string) $currency;
        }

        return new self(
            $gateways,
            $rates,
            FxFacts::fromArray((array) ($value['fx'] ?? [])),
            array_values(array_filter((array) ($value['settings_route'] ?? []), 'is_string')),
            $countryCurrency,
        );
    }

    /** The currency of `$country`. */
    public function localCurrency(string $country): ?string
    {
        return $this->countryCurrency[$country] ?? self::builtinCountryCurrency()[$country] ?? null;
    }

    /** The rate for a pair: the identity, direct, or inverted (a later rate replaces an earlier one). */
    public function findRate(Currency $from, Currency $to): ?FxRate
    {
        if ($from->equals($to)) {
            return FxRate::identity($from);
        }
        $direct = null;
        $inverse = null;
        foreach ($this->rates as $rate) {
            if ($rate->from->equals($from) && $rate->to->equals($to)) {
                $direct = $rate;
            } elseif ($rate->from->equals($to) && $rate->to->equals($from)) {
                $inverse = $rate;
            }
        }

        return $direct ?? $inverse?->inverse();
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'gateways' => $this->gateways === [] ? new stdClass : array_map(fn (GatewayFact $fact) => $fact->toArray(), $this->gateways),
            'rates' => array_map(fn (FxRate $rate) => $rate->toArray(), $this->rates),
            'fx' => $this->fx->toArray(),
            'settings_route' => $this->settingsRoute,
            'country_currency' => $this->countryCurrency === [] ? new stdClass : $this->countryCurrency,
        ];
    }

    /**
     * The built-in ISO 3166 → ISO 4217 table.
     *
     * @return array<string, string>
     */
    private static function builtinCountryCurrency(): array
    {
        if (self::$builtinCountryCurrency === null) {
            $text = @file_get_contents(dirname(__DIR__, 2).'/resources/data/country-currency.json');
            $table = $text === false ? null : json_decode($text, true);
            self::$builtinCountryCurrency = is_array($table) ? $table : [];
        }

        return self::$builtinCountryCurrency;
    }
}
