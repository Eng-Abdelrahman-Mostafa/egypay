<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;

/**
 * Stored rule documents: a settings value (a document, or JSON text holding one) and the rows of
 * the `payment_routing_rules` table.
 */
final class Documents
{
    /** The routing rules table. */
    public const TABLE = 'payment_routing_rules';

    /**
     * A stored rule-set document: null (or blank text) is no rules.
     *
     * @throws EgypayException `config` when it doesn't match the schema
     */
    public static function parse(mixed $value): ?RuleSet
    {
        if ($value === null || (is_string($value) && trim($value) === '')) {
            return null;
        }

        return is_string($value) ? RuleSet::fromJson($value) : RuleSet::fromValue($value);
    }

    /**
     * A settings layer (`routing_rules` in the `egypay` group); a locked central value locks every
     * rule in it.
     */
    public static function settingsLayer(Owner $owner, mixed $value, bool $locked = false): ?RuleLayer
    {
        $rules = self::parse($value);
        if ($rules === null) {
            return null;
        }
        $layer = RuleLayer::for($owner, 'settings', $rules);
        $layer->locked = $locked && $owner->isCentral();

        return $layer;
    }

    /**
     * The table layer of an owner from its rows, ordered by `position` then `id`. Each row holds
     * `rule_id`, `priority`, `enabled`, `locked` and `body` (the rule or patch JSON); the columns
     * win over the body for the id, `priority`, `enabled` and `locked`.
     *
     * @param  iterable<array{rule_id: string, priority: int|string, enabled: bool|int|string, locked: bool|int|string, body: string}>  $rows
     *
     * @throws EgypayException `config` when a stored rule is malformed
     */
    public static function tableLayer(Owner $owner, iterable $rows): ?RuleLayer
    {
        $set = new RuleSet;
        foreach ($rows as $row) {
            $id = (string) $row['rule_id'];
            try {
                $entry = RuleSet::entry(Decoder::value(json_decode((string) $row['body'], false, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING)), "stored routing rule `{$id}`");
            } catch (\JsonException $error) {
                throw EgypayException::config("stored routing rule `{$id}`: {$error->getMessage()}");
            }
            $entry->id = $id;
            $entry->enabled = filter_var($row['enabled'], FILTER_VALIDATE_BOOLEAN);
            if ($entry instanceof Rule) {
                $entry->priority = (int) $row['priority'];
                $entry->locked = filter_var($row['locked'], FILTER_VALIDATE_BOOLEAN) && $owner->isCentral();
                $entry->checkShape();
            }
            $set->rules[] = $entry;
        }

        return $set->rules === [] ? null : RuleLayer::for($owner, 'database', $set);
    }

    /**
     * The columns of a rule to store for `$owner` (insert or update by `tenant_id` + `rule_id`).
     *
     * @return array{rule_id: string, priority: int, enabled: bool, locked: bool, body: string}
     *
     * @throws EgypayException `config` when the rule is malformed
     */
    public static function row(Owner $owner, Rule|RulePatch $entry): array
    {
        if ($entry instanceof Rule) {
            $entry->checkShape();
        }

        return [
            'rule_id' => $entry->id,
            'priority' => $entry instanceof Rule ? $entry->priority : 0,
            'enabled' => $entry->enabled,
            'locked' => $entry instanceof Rule && $entry->locked && $owner->isCentral(),
            'body' => Json::encode($entry->toValue()),
        ];
    }
}
