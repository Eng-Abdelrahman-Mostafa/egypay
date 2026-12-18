<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The FX inputs of an evaluation: the rounding and the configured markup (a rule's wins). */
final class FxFacts
{
    public const ROUNDINGS = ['half_up', 'half_down', 'half_even', 'up', 'down', 'ceiling', 'floor', 'unnecessary'];

    public function __construct(
        public readonly string $rounding = 'half_up',
        public readonly int $markupBps = 0,
    ) {
        if (! in_array($rounding, self::ROUNDINGS, true)) {
            throw Decoder::fail("unknown rounding mode `{$rounding}`");
        }
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $markup = $value['markup_bps'] ?? 0;
        $markup = match (true) {
            is_int($markup) && $markup >= 0 && $markup <= 0xFFFFFFFF => $markup,
            is_string($markup) => Decoder::parseU32($markup) ?? throw Decoder::fail("`{$markup}` is not a markup"),
            default => throw Decoder::fail('fx.markup_bps must be an integer string'),
        };

        return new self(is_string($value['rounding'] ?? null) ? $value['rounding'] : 'half_up', $markup);
    }

    /** @return array<string, string> */
    public function toArray(): array
    {
        return ['rounding' => $this->rounding, 'markup_bps' => (string) $this->markupBps];
    }
}
