<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Illuminate\Database\ConnectionInterface;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Stancl\Tenancy\Tenancy;

/**
 * Settings rows in spatie/laravel-settings' `settings` table (`group`, `name`, `locked`, JSON
 * `payload`). Central rows live under the group itself; a tenant's rows live in its own database
 * (tenancy with a database per tenant), or in the central table under the group
 * `tenant:{tenant}:{group}`.
 */
final class DatabaseSettings implements SettingsProvider
{
    private string $table = 'settings';

    private ?string $connection = null;

    /** null: a tenant's rows are in its database when tenancy isolates databases */
    private ?bool $tenantDatabase = null;

    private string $tenantGroup = 'tenant:{tenant}:{group}';

    public static function new(): self
    {
        return new self;
    }

    /**
     * The directory of the migration creating spatie's `settings` table, for an application that
     * has none: publish it (`vendor:publish --tag=egypay-settings-migration`) or add the path to the
     * central (and, with a database per tenant, the tenant) migrations.
     */
    public static function migrationPath(): string
    {
        return dirname(__DIR__, 2).'/database/settings';
    }

    public function table(string $table): self
    {
        if (preg_match('/^[A-Za-z0-9_.]+$/', $table) !== 1) {
            throw EgypayException::config("invalid settings table name `{$table}`");
        }
        $copy = clone $this;
        $copy->table = $table;

        return $copy;
    }

    /** The central connection (default: the default connection). */
    public function connection(string $name): self
    {
        $copy = clone $this;
        $copy->connection = $name;

        return $copy;
    }

    /** Where tenants' rows live: their own database (true) or the central table (false). */
    public function tenantDatabase(bool $tenantDatabase): self
    {
        $copy = clone $this;
        $copy->tenantDatabase = $tenantDatabase;

        return $copy;
    }

    /** The central group of a tenant's rows (`{tenant}` and `{group}` are replaced). */
    public function tenantGroup(string $template): self
    {
        $copy = clone $this;
        $copy->tenantGroup = $template;

        return $copy;
    }

    /** Store a value (JSON) for `owner`. */
    public function put(Owner $owner, string $group, string $name, mixed $value, bool $locked = false): void
    {
        [$scope, $connection, $group] = $this->place($owner, $group);
        $scope->run(function () use ($connection, $group, $name, $value, $locked): void {
            $now = Carbon::now()->format('Y-m-d H:i:s');
            $this->open($connection)->table($this->table)->updateOrInsert(
                ['group' => $group, 'name' => $name],
                ['payload' => Json::encode($value), 'locked' => $locked, 'updated_at' => $now, 'created_at' => $now],
            );
        });
    }

    /** Delete a value of `owner`. */
    public function forget(Owner $owner, string $group, string $name): void
    {
        [$scope, $connection, $group] = $this->place($owner, $group);
        $scope->run(fn () => $this->open($connection)->table($this->table)->where('group', $group)->where('name', $name)->delete());
    }

    public function load(Owner $owner, string $group): array
    {
        [$scope, $connection, $group] = $this->place($owner, $group);

        return $scope->run(function () use ($connection, $group): array {
            $values = [];
            foreach ($this->open($connection)->table($this->table)->where('group', $group)->orderBy('name')->get(['name', 'payload', 'locked']) as $row) {
                $row = (array) $row;
                $name = (string) $row['name'];
                $payload = $row['payload'];
                try {
                    $value = $payload === null ? null : Json::decode((string) $payload);
                } catch (\JsonException $error) {
                    throw EgypayException::config("settings row {$group}.{$name}: payload isn't JSON: {$error->getMessage()}");
                }
                $locked = $row['locked'];
                $values[$name] = new SettingValue($value, $locked === true || $locked === 1 || $locked === '1' || $locked === 't');
            }

            return $values;
        });
    }

    public function name(): string
    {
        return 'database';
    }

    /** @return array{0: Scope, 1: ?string, 2: string} */
    private function place(Owner $owner, string $group): array
    {
        $tenant = $owner->tenantId();
        if ($tenant === null) {
            return [Scope::central(), $this->connection, $group];
        }
        if ($this->tenantDatabase ?? self::tenancyIsolatesDatabases()) {
            return [Scope::tenant($tenant), null, $group];
        }

        return [Scope::central(), $this->connection, str_replace(['{tenant}', '{group}'], [$tenant, $group], $this->tenantGroup)];
    }

    private static function tenancyIsolatesDatabases(): bool
    {
        if (! class_exists(Tenancy::class)) {
            return false;
        }
        $bootstrappers = config('tenancy.bootstrappers', []);

        return is_array($bootstrappers) && in_array('Stancl\\Tenancy\\Bootstrappers\\DatabaseTenancyBootstrapper', $bootstrappers, true);
    }

    private function open(?string $connection): ConnectionInterface
    {
        return $connection === null ? DB::connection() : DB::connection($connection);
    }
}
