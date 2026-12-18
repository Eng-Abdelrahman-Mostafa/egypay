<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Closure;
use Egypay\Egypay;
use Egypay\Store\Store;
use Egypay\Tenancy\Owner;

/**
 * Rules in the `payment_routing_rules` table (`EGYPAY_ROUTING_RULES_TABLE=true`), one row per
 * rule or patch, read from each owner's payment storage in `position` order.
 */
final class DatabaseRules implements RuleSource
{
    /** @param  (Closure(Owner, callable): mixed)|null  $storage  runs work on an owner's storage connection */
    public function __construct(private readonly ?Closure $storage = null) {}

    public function layers(Owner $owner): array
    {
        $rows = $this->inStorage($owner, fn () => array_map(
            fn ($row) => (array) $row,
            Store::table(Documents::TABLE)->where('tenant_id', $owner->key)->orderBy('position')->orderBy('id')->get()->all(),
        ));
        /** @var list<array{rule_id: string, priority: int|string, enabled: bool|int|string, locked: bool|int|string, body: string}> $rows */
        $layer = Documents::tableLayer($owner, $rows);

        return $layer === null ? [] : [$layer];
    }

    public function name(): string
    {
        return 'database';
    }

    /**
     * Insert or replace a rule (or a patch) of `$owner`, on the current connection. A new rule
     * goes last unless `$position` says otherwise; each write bumps its `version`.
     */
    public static function put(Owner $owner, Rule|RulePatch $entry, ?int $position = null, ?string $updatedBy = null): void
    {
        $row = Documents::row($owner, $entry);
        $now = Store::now();
        $scope = fn () => Store::table(Documents::TABLE)->where('tenant_id', $owner->key)->where('rule_id', $entry->id);
        $existing = $scope()->first();
        $values = [
            'priority' => $row['priority'],
            'enabled' => $row['enabled'],
            'locked' => $row['locked'],
            'body' => $row['body'],
            'updated_by' => $updatedBy,
            'updated_at' => $now,
        ];
        if ($existing !== null) {
            $existing = (array) $existing;
            $scope()->update($values + [
                'position' => $position ?? (int) $existing['position'],
                'version' => (int) $existing['version'] + 1,
            ]);

            return;
        }
        Store::table(Documents::TABLE)->insert($values + [
            'tenant_id' => $owner->key,
            'rule_id' => $entry->id,
            'position' => $position ?? Store::table(Documents::TABLE)->where('tenant_id', $owner->key)->count(),
            'version' => 1,
            'created_at' => $now,
        ]);
    }

    /** Delete a rule of `$owner`, on the current connection; whether one was deleted. */
    public static function delete(Owner $owner, string $id): bool
    {
        return Store::table(Documents::TABLE)->where('tenant_id', $owner->key)->where('rule_id', $id)->delete() > 0;
    }

    private function inStorage(Owner $owner, callable $work): mixed
    {
        if ($this->storage !== null) {
            return ($this->storage)($owner, $work);
        }

        return app(Egypay::class)->payments()->inStorage($owner, $work);
    }
}
