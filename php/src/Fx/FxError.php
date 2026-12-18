<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;

/**
 * Why a conversion or a refund share could not be computed. The codes are shared with the other
 * ports and the conformance vectors; the error thrown is `EgypayException::fx($code)`.
 */
enum FxError: string
{
    /** A positive amount converted to less than one minor unit. */
    case AmountTooSmall = 'amount_too_small';
    /** `Rounding::Unnecessary` and the result is inexact. */
    case RoundingNecessary = 'rounding_necessary';
    /** A rate or `per` that isn't a positive decimal. */
    case InvalidRate = 'invalid_rate';
    /** The rate's currencies don't match the conversion. */
    case CurrencyMismatch = 'currency_mismatch';
    /** The refund would exceed the base total. */
    case RefundExceedsPaid = 'refund_exceeds_paid';
    /** No rate for the pair. */
    case RateNotFound = 'rate_not_found';
    /** The numbers are too large to convert exactly. */
    case Overflow = 'overflow';

    /** The wire code (`amount_too_small`, …). */
    public function code(): string
    {
        return $this->value;
    }

    /** The `fx` error carrying this code. */
    public function exception(): EgypayException
    {
        return EgypayException::fx($this->value);
    }

    /** The code of an `fx` error, null for any other error. */
    public static function of(EgypayException $error): ?self
    {
        $code = $error->errorCode === 'fx' ? $error->detail('code') : null;

        return is_string($code) ? self::tryFrom($code) : null;
    }
}
