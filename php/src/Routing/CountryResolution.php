<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The resolved country and where it came from; signals are kept as country codes only. */
final class CountryResolution
{
    /**
     * @param  array<string, string|null>  $signals  each signal normalised (null: missing or malformed)
     * @param  bool  $ipAnonymous  the IP signal was `T1` (Tor)
     */
    public function __construct(
        public readonly ?string $value = null,
        public readonly ?CountrySource $source = null,
        public readonly array $signals = [],
        public readonly bool $ipAnonymous = false,
    ) {}

    /** @return array{value: string|null, source: string|null, signals: array<string, string|null>|\stdClass, ip_anonymous: bool} */
    public function toArray(): array
    {
        return [
            'value' => $this->value,
            'source' => $this->source?->value,
            'signals' => $this->signals === [] ? new \stdClass : $this->signals,
            'ip_anonymous' => $this->ipAnonymous,
        ];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $signals = [];
        foreach ((array) ($value['signals'] ?? []) as $key => $signal) {
            $signals[(string) $key] = is_string($signal) ? $signal : null;
        }
        $source = is_string($value['source'] ?? null) ? CountrySource::tryFrom($value['source']) : null;

        return new self(
            is_string($value['value'] ?? null) ? $value['value'] : null,
            $source,
            $signals,
            ($value['ip_anonymous'] ?? false) === true,
        );
    }
}
