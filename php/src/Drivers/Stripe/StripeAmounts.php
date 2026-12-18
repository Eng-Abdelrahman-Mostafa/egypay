<?php

declare(strict_types=1);

namespace Egypay\Drivers\Stripe;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Support\Json;
use Throwable;

/** Stripe's wire amounts: integers in the currency's Stripe exponent (not always ISO's). */
final class StripeAmounts
{
    /** Currencies Stripe charges without decimals (its wire amount is whole units). */
    public const ZERO_DECIMAL = ['BIF', 'CLP', 'DJF', 'GNF', 'JPY', 'KMF', 'KRW', 'MGA', 'PYG', 'RWF', 'VND', 'VUV', 'XAF', 'XOF', 'XPF'];

    /** Sent as two-decimal amounts whose decimals must be `00`. */
    public const TWO_DECIMAL_WHOLE = ['ISK', 'UGX'];

    /** Three-decimal currencies (UAE accounts only). */
    public const THREE_DECIMAL = ['BHD', 'JOD', 'KWD', 'OMR', 'TND'];

    /** The exponent Stripe's wire amounts use for `$currency`. */
    public static function wireExponent(string $currency): int
    {
        $code = strtoupper($currency);

        return match (true) {
            in_array($code, self::ZERO_DECIMAL, true) => 0,
            in_array($code, self::THREE_DECIMAL, true) => 3,
            default => 2,
        };
    }

    /**
     * An amount as Stripe's wire integer.
     *
     * @throws EgypayException invalid_request when it can't be expressed (ISK/UGX fractions)
     */
    public static function toWire(Money $money): int
    {
        $code = $money->currency->code;
        $iso = $money->currency->exponent();
        $wire = self::wireExponent($code);
        if ($wire >= $iso) {
            $factor = 10 ** ($wire - $iso);
            if ($money->minor !== 0 && abs($money->minor) > intdiv(PHP_INT_MAX, $factor)) {
                throw EgypayException::invalidRequest('amount too large');
            }
            $minor = $money->minor * $factor;
        } else {
            $factor = 10 ** ($iso - $wire);
            if ($money->minor % $factor !== 0) {
                throw EgypayException::invalidRequest("Stripe takes {$code} in whole units");
            }
            $minor = intdiv($money->minor, $factor);
        }
        if (in_array($code, self::TWO_DECIMAL_WHOLE, true) && $minor % 100 !== 0) {
            throw EgypayException::invalidRequest("Stripe takes {$code} in whole units");
        }

        return $minor;
    }

    /** A Stripe wire integer as an amount. */
    public static function fromWire(int $amount, Currency $currency): Money
    {
        $iso = $currency->exponent();
        $wire = self::wireExponent($currency->code);
        if ($wire >= $iso) {
            return new Money(intdiv($amount, 10 ** ($wire - $iso)), $currency);
        }
        $factor = 10 ** ($iso - $wire);
        $minor = $amount * $factor;

        return new Money(is_int($minor) ? $minor : ($amount < 0 ? PHP_INT_MIN : PHP_INT_MAX), $currency);
    }

    /** A currency code from a payload (lower-case on the wire), or null. */
    public static function currency(?string $code): ?Currency
    {
        if ($code === null) {
            return null;
        }
        try {
            return Currency::of(strtoupper($code));
        } catch (Throwable) {
            return null;
        }
    }

    /** The object's `currency`, or the fallback. */
    public static function currencyOf(mixed $value, Currency $fallback): Currency
    {
        return self::currency(Json::text($value, '/currency')) ?? $fallback;
    }

    /** The wire integer at `$pointer` as an amount in the object's currency. */
    public static function at(mixed $value, string $pointer, Currency $fallback): ?Money
    {
        $amount = Json::at($value, $pointer);
        if (! is_int($amount)) {
            return null;
        }

        return self::fromWire($amount, self::currencyOf($value, $fallback));
    }
}
