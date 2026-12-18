<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Exceptions\EgypayException;

/** How one settings group maps to a driver's config: no group or property name is hard-coded. */
final class CredentialMap
{
    /** @var list<array{property: string, key: string, kind: CredentialKind}> */
    private array $fields = [];

    private ?string $mode = null;

    private ?string $enabled = null;

    private ?string $driver = null;

    /** A map reading settings group `group`. */
    public function __construct(private readonly string $group) {}

    public static function new(string $group): self
    {
        return new self($group);
    }

    /** Add a field of any kind. */
    public function push(string $key, string $property, CredentialKind $kind): self
    {
        $copy = clone $this;
        $copy->fields[] = ['property' => $property, 'key' => $key, 'kind' => $kind];

        return $copy;
    }

    /** Driver option `key` from property `property` (plain text). */
    public function field(string $key, string $property): self
    {
        return $this->push($key, $property, CredentialKind::Option);
    }

    /** Driver secret `key` from property `property`, stored in plain text. */
    public function secret(string $key, string $property): self
    {
        return $this->push($key, $property, CredentialKind::Secret);
    }

    /**
     * Driver secret `key` from property `property`, stored encrypted with `Crypt::encrypt` or
     * `Crypt::encryptString`. A value that doesn't decrypt is an error, never used as is.
     */
    public function encrypted(string $key, string $property): self
    {
        return $this->push($key, $property, CredentialKind::Encrypted);
    }

    /**
     * Driver secret `key` from property `property`, decrypted when it is a `Crypt` envelope and
     * used as is otherwise (while an application migrates its values to encryption).
     */
    public function maybeEncrypted(string $key, string $property): self
    {
        return $this->push($key, $property, CredentialKind::MaybeEncrypted);
    }

    /**
     * Read the mode from property `property`: `live`/`production`/`prod` is live,
     * `test`/`sandbox`/`staging`/`testing` is sandbox; anything else is an error (never live by
     * accident).
     */
    public function modeField(string $property): self
    {
        $copy = clone $this;
        $copy->mode = $property;

        return $copy;
    }

    /**
     * Read whether the gateway is enabled from property `property` (a falsy value disables new
     * checkouts; webhooks of earlier payments are still verified).
     */
    public function enabledField(string $property): self
    {
        $copy = clone $this;
        $copy->enabled = $property;

        return $copy;
    }

    /** The driver behind this config, when the config name isn't the driver's. */
    public function driver(string $driver): self
    {
        $copy = clone $this;
        $copy->driver = $driver;

        return $copy;
    }

    /** The settings group. */
    public function group(): string
    {
        return $this->group;
    }

    /** @return list<array{property: string, key: string, kind: CredentialKind}> */
    public function fields(): array
    {
        return $this->fields;
    }

    public function modeProperty(): ?string
    {
        return $this->mode;
    }

    public function enabledProperty(): ?string
    {
        return $this->enabled;
    }

    public function driverName(): ?string
    {
        return $this->driver;
    }

    /**
     * A map from configuration: `{"group", "driver"?, "fields": [{"key", "property", "kind"}],
     * "mode"?, "enabled"?}` (`kind`: option, secret, encrypted, maybe_encrypted).
     *
     * @param  array<string, mixed>  $value
     *
     * @throws EgypayException `config` for an unknown field kind or a missing group
     */
    public static function fromArray(array $value): self
    {
        if (! isset($value['group']) || ! is_string($value['group']) || $value['group'] === '') {
            throw EgypayException::config('a settings credential map needs a `group`');
        }
        $map = new self($value['group']);
        foreach ((array) ($value['fields'] ?? []) as $field) {
            $field = (array) $field;
            $kind = CredentialKind::tryFrom((string) ($field['kind'] ?? 'option'))
                ?? throw EgypayException::config('unknown settings field kind `'.((string) $field['kind']).'`');
            $map = $map->push((string) ($field['key'] ?? ''), (string) ($field['property'] ?? $field['key'] ?? ''), $kind);
        }
        if (isset($value['mode']) && is_string($value['mode'])) {
            $map = $map->modeField($value['mode']);
        }
        if (isset($value['enabled']) && is_string($value['enabled'])) {
            $map = $map->enabledField($value['enabled']);
        }
        if (isset($value['driver']) && is_string($value['driver'])) {
            $map = $map->driver($value['driver']);
        }

        return $map;
    }
}
