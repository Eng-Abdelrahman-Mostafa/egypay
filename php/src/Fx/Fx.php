<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;

/**
 * Currency conversion: exact rational arithmetic with a single rounding at the end.
 *
 * ```text
 * exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
 * result = round(exact / step, rounding) × step
 * ```
 *
 * A positive amount that converts to nothing is an error (`amount_too_small`), never a free
 * payment. Every failure is an `EgypayException::fx($code)` (see {@see FxError}).
 */
final class Fx
{
    /**
     * Convert `base` with `rate` into `rate.to`, rounding once to a multiple of `step` (the
     * gateway's granularity, at least 1), with an optional markup in basis points applied before
     * the rounding.
     *
     * @throws EgypayException `fx`: `currency_mismatch`, `invalid_rate`, `rounding_necessary`,
     *                         `amount_too_small`, `overflow`
     */
    public static function convert(Money $base, Rate $rate, Rounding $rounding = Rounding::HalfUp, int $markupBps = 0, int $step = 1): Money
    {
        if (! $rate->from->equals($base->currency)) {
            throw FxError::CurrencyMismatch->exception();
        }
        $ratio = $rate->from->equals($rate->to) && $rate->rate === $rate->per ? ['1', '1'] : $rate->ratio();
        $shift = $rate->to->exponent() - $base->currency->exponent();
        $power = Exact::pow10(abs($shift));
        $scale = $shift >= 0 ? [$power, '1'] : ['1', $power];
        $markup = Exact::reduce((string) (10_000 + max(0, $markupBps)), '10000');
        $step = (string) max($step, 1);

        $exact = [(string) $base->minor, '1'];
        $exact = Exact::mulFrac($exact, $ratio);
        $exact = Exact::mulFrac($exact, $scale);
        $exact = Exact::mulFrac($exact, $markup);
        $exact = Exact::mulFrac($exact, ['1', $step]);
        $units = Exact::round($exact[0], $exact[1], $rounding);
        $minor = Exact::mul($units, $step);
        if ($base->minor > 0 && BigInt::cmp($minor, '1') < 0) {
            throw FxError::AmountTooSmall->exception();
        }
        if (! BigInt::fitsI64($minor)) {
            throw FxError::Overflow->exception();
        }

        return new Money(BigInt::toInt($minor), $rate->to);
    }

    /**
     * Round an amount already in its currency to a multiple of `step` (half up). Used for
     * surcharged totals in a currency whose gateway takes only multiples of a step.
     */
    public static function roundToStep(Money $amount, int $step): Money
    {
        $step = max($step, 1);
        if ($amount->minor % $step === 0) {
            return $amount;
        }
        $units = Exact::round((string) $amount->minor, (string) $step, Rounding::HalfUp);
        $minor = BigInt::mul($units, (string) $step);

        return new Money(BigInt::fitsI64($minor) ? BigInt::toInt($minor) : $amount->minor, $amount->currency);
    }

    /**
     * The presentment share of a refund given in the base currency, rounded cumulatively so many
     * small refunds never exceed the presentment total and the refund that completes the base
     * total refunds exactly the remainder:
     *
     * ```text
     * cumulative_after   = round_half_up((base_refunded_before + base_refund) × presentment_total / base_total)
     * presentment_refund = cumulative_after − presentment_refunded_before
     * ```
     *
     * @throws EgypayException `fx`: `currency_mismatch`, `refund_exceeds_paid`, `overflow`
     */
    public static function refundShare(Money $baseTotal, Money $presentmentTotal, Money $baseRefund, Money $baseRefundedBefore, Money $presentmentRefundedBefore): Money
    {
        if (! $baseRefund->currency->equals($baseTotal->currency)
            || ! $baseRefundedBefore->currency->equals($baseTotal->currency)
            || ! $presentmentRefundedBefore->currency->equals($presentmentTotal->currency)) {
            throw FxError::CurrencyMismatch->exception();
        }
        $after = BigInt::add((string) $baseRefundedBefore->minor, (string) $baseRefund->minor);
        if ($baseRefund->minor <= 0 || BigInt::cmp($after, (string) $baseTotal->minor) > 0 || $baseTotal->minor <= 0) {
            throw FxError::RefundExceedsPaid->exception();
        }
        $cumulative = Exact::round(Exact::mul($after, (string) $presentmentTotal->minor), (string) $baseTotal->minor, Rounding::HalfUp);
        $share = BigInt::sub($cumulative, (string) $presentmentRefundedBefore->minor);
        if (BigInt::isNegative($share)) {
            throw FxError::RefundExceedsPaid->exception();
        }
        if (! BigInt::fitsI64($share)) {
            throw FxError::Overflow->exception();
        }

        return new Money(BigInt::toInt($share), $presentmentTotal->currency);
    }
}
