<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Config\EgypayConfig;
use Egypay\Fx\Rates;
use Egypay\Fx\StaticRates;
use Illuminate\Support\Facades\Log;
use Throwable;

/** The routing inputs a manager starts with, from its configuration. */
final class RoutingDefaults
{
    /**
     * The rule sources: the configured rules (`EGYPAY_ROUTING_RULES` or `_PATH`, when set), the
     * `routing_rules` setting, and the rules table when `EGYPAY_ROUTING_RULES_TABLE` is on.
     */
    public static function rules(EgypayConfig $config): RuleSources
    {
        $sources = new RuleSources;
        $document = $config->routingRules;
        $path = $config->routingRulesPath;
        if (($document !== null && $document !== '') || ($path !== null && $path !== '')) {
            $sources = $sources->with(ConfigRules::fromConfig($document, $path));
        }
        $sources = $sources->with(new SettingsRules);
        if ($config->routingRulesTable) {
            $sources = $sources->with(new DatabaseRules);
        }

        return $sources;
    }

    /** The exchange rates: none, unless `EGYPAY_FX_RATES` sets static ones. */
    public static function rates(EgypayConfig $config): Rates
    {
        if ($config->fxRates === null || trim($config->fxRates) === '') {
            return new Rates;
        }
        try {
            return new Rates(StaticRates::parse($config->fxRates));
        } catch (Throwable $error) {
            Log::error('egypay ignored EGYPAY_FX_RATES', ['error' => $error->getMessage()]);

            return new Rates;
        }
    }
}
