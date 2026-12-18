<?php

declare(strict_types=1);

namespace Egypay\Config;

use Egypay\Exceptions\EgypayException;

/**
 * One configured gateway: its name, the driver it uses, the mode, credentials (secrets) and
 * options. A gateway's name may differ from its driver (`paymob_wallets` using `paymob`).
 */
final class DriverConfig
{
    /** Options every driver understands. */
    public const COMMON_OPTIONS = ['enabled', 'methods', 'currencies', 'min_minor', 'max_minor', 'amount_policy', 'label', 'logo'];

    /**
     * @param  array<string, string>  $credentials
     * @param  array<string, string>  $options
     */
    public function __construct(
        public string $name,
        public string $driver = '',
        public Mode $mode = Mode::Sandbox,
        public array $credentials = [],
        public array $options = [],
    ) {
        if ($this->driver === '') {
            $this->driver = $name;
        }
    }

    public static function make(string $driver): self
    {
        return new self($driver, $driver);
    }

    public function using(string $driver): self
    {
        $this->driver = $driver;

        return $this;
    }

    public function named(string $name): self
    {
        $this->name = $name;

        return $this;
    }

    public function mode(Mode $mode): self
    {
        $this->mode = $mode;

        return $this;
    }

    public function credential(string $key, string $value): self
    {
        $this->credentials[$key] = $value;

        return $this;
    }

    public function option(string $key, string $value): self
    {
        $this->options[$key] = $value;

        return $this;
    }

    /** A secret, or `not_configured` when it is missing or blank. */
    public function secret(string $key): string
    {
        $value = $this->credentials[$key] ?? '';
        if (trim($value) === '') {
            throw EgypayException::notConfigured($this->name, $key);
        }

        return $value;
    }

    public function hasSecret(string $key): bool
    {
        return trim($this->credentials[$key] ?? '') !== '';
    }

    /** An option, or `not_configured`. */
    public function require(string $key): string
    {
        return $this->get($key) ?? throw EgypayException::notConfigured($this->name, $key);
    }

    /** An option, trimmed; null when missing or blank. */
    public function get(string $key): ?string
    {
        $value = trim($this->options[$key] ?? '');

        return $value === '' ? null : $value;
    }

    public function baseUrl(string $sandbox, string $live): string
    {
        return rtrim($this->get('base_url') ?? ($this->mode === Mode::Live ? $live : $sandbox), '/');
    }

    public function isEnabled(): bool
    {
        $value = $this->get('enabled');

        return $value === null || ! in_array(strtolower($value), ['false', '0', 'no', 'off'], true);
    }

    /** @return list<string> */
    public function methods(): array
    {
        return self::csv($this->get('methods'));
    }

    /** @return list<string> */
    public function currencies(): array
    {
        return array_map(strtoupper(...), self::csv($this->get('currencies')));
    }

    public function minMinor(): ?int
    {
        return self::integer($this->get('min_minor'));
    }

    public function maxMinor(): ?int
    {
        return self::integer($this->get('max_minor'));
    }

    public function amountPolicy(): AmountPolicy
    {
        $value = $this->get('amount_policy');

        return ($value !== null ? AmountPolicy::tryParse($value) : null) ?? AmountPolicy::Exact;
    }

    public function label(): string
    {
        return $this->get('label') ?? $this->name;
    }

    public function logo(): string
    {
        return $this->get('logo') ?? $this->driver;
    }

    /** @return list<string> the non-empty secret values, for redaction */
    public function secretValues(): array
    {
        return array_values(array_filter($this->credentials, fn (string $value) => $value !== ''));
    }

    /**
     * Read `EGYPAY_<NAME>_<KEY>` variables from an environment lookup.
     *
     * @param  callable(string): ?string  $env
     * @param  list<string>  $secrets
     * @param  list<string>  $options
     */
    public function readEnv(callable $env, array $secrets, array $options): self
    {
        $prefix = 'EGYPAY_'.self::envName($this->name).'_';
        foreach ($secrets as $key) {
            $value = $env($prefix.strtoupper($key));
            if ($value !== null) {
                $this->credentials[$key] = $value;
            }
        }
        foreach ($options as $key) {
            $value = $env($prefix.strtoupper($key));
            if ($value !== null) {
                $this->options[$key] = $value;
            }
        }
        $mode = $env($prefix.'MODE');
        if ($mode !== null && ($parsed = Mode::tryParse($mode)) !== null) {
            $this->mode = $parsed;
        }
        $driver = $env($prefix.'DRIVER');
        if ($driver !== null) {
            $this->driver = $driver;
        }

        return $this;
    }

    /** The environment-variable segment of a gateway name (`my-gateway` → `MY_GATEWAY`). */
    public static function envName(string $name): string
    {
        return (string) preg_replace('/[^A-Z0-9]/', '_', strtoupper($name));
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $driver = (string) ($value['driver'] ?? $value['name'] ?? '');
        $config = new self((string) ($value['name'] ?? $driver), $driver);
        if (($value['mode'] ?? null) === 'live') {
            $config->mode = Mode::Live;
        }
        foreach ((array) ($value['credentials'] ?? []) as $key => $secret) {
            $config->credentials[(string) $key] = (string) $secret;
        }
        foreach ((array) ($value['options'] ?? []) as $key => $option) {
            $config->options[(string) $key] = is_bool($option) ? ($option ? 'true' : 'false') : (string) $option;
        }

        return $config;
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        ksort($this->credentials);
        ksort($this->options);

        return [
            'name' => $this->name,
            'driver' => $this->driver,
            'mode' => $this->mode->value,
            'credentials' => $this->credentials,
            'options' => $this->options,
        ];
    }

    /** @return list<string> */
    private static function csv(?string $value): array
    {
        if ($value === null) {
            return [];
        }

        return array_values(array_filter(array_map(fn ($part) => strtolower(trim($part)), explode(',', $value)), fn ($part) => $part !== ''));
    }

    private static function integer(?string $value): ?int
    {
        return $value !== null && preg_match('/^-?\d+$/', $value) ? (int) $value : null;
    }
}
