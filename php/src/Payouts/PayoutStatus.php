<?php

declare(strict_types=1);

namespace Egypay\Payouts;

/** A payout's state at the provider. */
enum PayoutStatus: string
{
    /** Accepted, not finished. */
    case Pending = 'pending';

    /** The money arrived. */
    case Succeeded = 'succeeded';

    /** Refused or reversed. */
    case Failed = 'failed';

    /** A stored status; anything unknown is pending. */
    public static function parse(string $value): self
    {
        return self::tryFrom($value) ?? self::Pending;
    }
}
