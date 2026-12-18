<?php

declare(strict_types=1);

namespace Egypay\Fx;

/** FX settings: rounding, markup, quote lifetime. */
final class FxSettings
{
    /**
     * @param  Rounding  $rounding  the one rounding (`EGYPAY_FX_ROUNDING`, default `half_up`)
     * @param  int  $markupBps  a spread in basis points added before the rounding
     *                          (`EGYPAY_FX_MARKUP_BPS`, default 0); a route rule's `markup_bps`
     *                          replaces it for the candidates it routes
     * @param  int  $quoteTtlSeconds  how long a quote's rate is locked (`EGYPAY_FX_QUOTE_TTL`,
     *                                default 1800)
     */
    public function __construct(
        public Rounding $rounding = Rounding::HalfUp,
        public int $markupBps = 0,
        public int $quoteTtlSeconds = 30 * 60,
    ) {}

    /** @param  array<string, mixed>  $value  the serde shape */
    public static function fromArray(array $value): self
    {
        return new self(
            isset($value['rounding']) ? Rounding::parse((string) $value['rounding']) : Rounding::HalfUp,
            (int) ($value['markup_bps'] ?? 0),
            (int) ($value['quote_ttl_seconds'] ?? 30 * 60),
        );
    }

    /** @return array{rounding: string, markup_bps: int, quote_ttl_seconds: int} */
    public function toArray(): array
    {
        return ['rounding' => $this->rounding->value, 'markup_bps' => $this->markupBps, 'quote_ttl_seconds' => $this->quoteTtlSeconds];
    }
}
