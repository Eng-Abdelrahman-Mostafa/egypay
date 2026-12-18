<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use JsonException;

/**
 * Setting values from environment variables: `EGYPAY__CURRENCY=SAR` for the central application,
 * `EGYPAY__TENANT_7__CURRENCY=SAR` for tenant `7` (the group upper-cased, double underscores, the
 * setting name lower-cased). A value that parses as JSON is used as JSON (`true`, `15`, `["a"]`),
 * anything else as a string. `EGYPAY__LOCKED__MODE` sets a locked central value.
 *
 * The single-underscore `EGYPAY_*` variables stay the configuration layer.
 */
final class EnvSettings implements SettingsProvider
{
    /** @param  array<string, string>|null  $vars  null: the process environment, read on every lookup */
    public function __construct(private readonly ?array $vars = null) {}

    /** Read the process environment on every lookup. */
    public static function new(): self
    {
        return new self;
    }

    /**
     * Read these variables instead of the process environment (tests, dotenv maps).
     *
     * @param  array<string, string>  $vars
     */
    public static function fromVars(array $vars): self
    {
        return new self($vars);
    }

    public function load(Owner $owner, string $group): array
    {
        $prefix = strtoupper($group).'__';
        $tenant = $owner->tenantId();
        $tenantPrefix = $tenant === null ? null : 'TENANT_'.strtoupper($tenant).'__';
        $values = [];
        foreach ($this->vars() as $key => $raw) {
            if (! str_starts_with($key, $prefix)) {
                continue;
            }
            $rest = substr($key, strlen($prefix));
            if ($tenantPrefix === null) {
                if (str_starts_with($rest, 'LOCKED__')) {
                    $values[strtolower(substr($rest, strlen('LOCKED__')))] = SettingValue::locked(self::value($raw));
                } elseif (! str_starts_with($rest, 'TENANT_')) {
                    // A locked value of the same name wins whatever the variables' order.
                    $values[strtolower($rest)] ??= SettingValue::new(self::value($raw));
                }
            } elseif (str_starts_with($rest, $tenantPrefix)) {
                $values[strtolower(substr($rest, strlen($tenantPrefix)))] = SettingValue::new(self::value($raw));
            }
        }
        ksort($values, SORT_STRING);

        return $values;
    }

    public function name(): string
    {
        return 'env';
    }

    /** A variable's value: its JSON when it parses as JSON, the text otherwise. */
    public static function value(string $raw): mixed
    {
        try {
            return Json::decode($raw);
        } catch (JsonException) {
            return $raw;
        }
    }

    /** @return array<string, string> the variables, sorted by name */
    private function vars(): array
    {
        if ($this->vars !== null) {
            $vars = $this->vars;
        } else {
            $vars = [];
            foreach ([$_SERVER, $_ENV, getenv()] as $source) {
                foreach ($source as $key => $value) {
                    if (is_string($key) && is_string($value)) {
                        $vars[$key] = $value;
                    }
                }
            }
        }
        ksort($vars, SORT_STRING);

        return $vars;
    }
}
