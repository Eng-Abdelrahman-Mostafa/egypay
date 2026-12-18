<?php

declare(strict_types=1);

namespace Egypay\Payouts;

/** What a payout driver reports. */
final class PayoutResult
{
    /** @param  mixed  $raw  the provider's answer, redacted */
    public function __construct(
        public PayoutStatus $status,
        public ?string $providerReference = null,
        public mixed $raw = null,
    ) {}
}
