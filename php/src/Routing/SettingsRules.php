<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Settings\EgypaySettings;
use Egypay\Settings\SettingsProviders;
use Egypay\Tenancy\Owner;

/**
 * Rules held in the setting `routing_rules` of the `egypay` group (a rule-set document, or JSON
 * text holding one), from the given providers or the application's bound {@see SettingsProviders}.
 * A locked central value locks every rule in it.
 */
final class SettingsRules implements RuleSource
{
    public function __construct(private readonly ?SettingsProviders $providers = null) {}

    public function layers(Owner $owner): array
    {
        $providers = $this->providers;
        if ($providers === null) {
            if (! app()->bound(SettingsProviders::class)) {
                return [];
            }
            /** @var SettingsProviders $providers */
            $providers = app(SettingsProviders::class);
        }
        $layers = [];
        foreach ($providers->values($owner, EgypaySettings::GROUP, 'routing_rules') as $value) {
            $layer = Documents::settingsLayer($owner, $value->value, $value->locked);
            if ($layer !== null) {
                $layers[] = $layer;
            }
        }

        return $layers;
    }

    public function name(): string
    {
        return 'settings';
    }
}
