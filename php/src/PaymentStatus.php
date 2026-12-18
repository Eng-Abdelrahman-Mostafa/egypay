<?php

declare(strict_types=1);

namespace Egypay;

use Egypay\Exceptions\EgypayException;

/** The normalised payment status (R5). */
enum PaymentStatus: string
{
    case Pending = 'pending';
    case RequiresAction = 'requires_action';
    case Authorized = 'authorized';
    case Paid = 'paid';
    case PartiallyRefunded = 'partially_refunded';
    case Refunded = 'refunded';
    case Voided = 'voided';
    case Failed = 'failed';
    case Expired = 'expired';
    case Cancelled = 'cancelled';

    public static function parse(string $value): self
    {
        return self::tryFrom($value) ?? throw EgypayException::invalidRequest("`{$value}` is not a payment status");
    }

    /** Money was taken (and may have been given back since). */
    public function isPaid(): bool
    {
        return in_array($this, [self::Paid, self::PartiallyRefunded, self::Refunded], true);
    }

    /** The payment can still move. */
    public function isOpen(): bool
    {
        return in_array($this, [self::Pending, self::RequiresAction, self::Authorized], true);
    }

    public function isUnsuccessful(): bool
    {
        return in_array($this, [self::Failed, self::Expired, self::Cancelled, self::Voided], true);
    }

    private function rank(): int
    {
        return match ($this) {
            self::Pending => 0,
            self::RequiresAction => 1,
            self::Authorized => 2,
            self::Failed, self::Expired, self::Cancelled => 3,
            self::Paid => 4,
            self::PartiallyRefunded => 5,
            self::Refunded, self::Voided => 6,
        };
    }

    /** The forward-only state machine: whether a payment may move from this status to `$next`. */
    public function canTransitionTo(self $next): bool
    {
        if ($this === $next) {
            return false;
        }

        return match ($this) {
            self::Refunded, self::Voided => false,
            self::Failed, self::Expired, self::Cancelled => in_array($next, [self::Authorized, self::Paid], true),
            self::Paid, self::PartiallyRefunded => in_array($next, [self::PartiallyRefunded, self::Refunded, self::Voided], true),
            self::Authorized => ! in_array($next, [self::Pending, self::RequiresAction], true),
            self::Pending, self::RequiresAction => $next->rank() > $this->rank(),
        };
    }
}
