<?php

declare(strict_types=1);

namespace Egypay\Settings;

use Egypay\Tenancy\Owner;
use Illuminate\Support\Carbon;

/** Wraps a provider with a per-owner, per-group cache that lives `ttl` seconds (60 by default). */
final class CachedSettings implements SettingsProvider
{
    /** @var array<string, array{owner: string, at: float, values: array<string, SettingValue>}> */
    private array $entries = [];

    private float $ttl = 60.0;

    public function __construct(private readonly SettingsProvider $inner) {}

    /** Cache `$inner`'s answers for 60 seconds. */
    public static function new(SettingsProvider $inner): self
    {
        return new self($inner);
    }

    /** How long an answer is reused, in seconds. */
    public function ttl(int|float $seconds): self
    {
        $this->ttl = (float) $seconds;

        return $this;
    }

    /** Drop every cached answer (call after changing stored values). */
    public function forgetAll(): void
    {
        $this->entries = [];
    }

    /** Drop the cached answers of `$owner`. */
    public function forget(Owner $owner): void
    {
        $this->entries = array_filter($this->entries, fn (array $entry) => $entry['owner'] !== $owner->key);
    }

    public function load(Owner $owner, string $group): array
    {
        $key = $owner->key."\0".$group;
        $now = (float) Carbon::now()->getPreciseTimestamp(3) / 1000;
        $entry = $this->entries[$key] ?? null;
        if ($entry !== null && $now - $entry['at'] < $this->ttl) {
            return $entry['values'];
        }
        $values = $this->inner->load($owner, $group);
        $this->entries[$key] = ['owner' => $owner->key, 'at' => $now, 'values' => $values];

        return $values;
    }

    public function name(): string
    {
        return $this->inner->name();
    }
}
