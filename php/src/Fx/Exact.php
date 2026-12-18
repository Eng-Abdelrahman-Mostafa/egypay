<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Egypay\Exceptions\EgypayException;

/**
 * Checked 128-bit rational arithmetic over {@see BigInt} strings: every product that leaves the
 * i128 range is an `overflow`, as in the reference implementation.
 *
 * @internal
 */
final class Exact
{
    /** `a × b`, or `overflow`. */
    public static function mul(string $a, string $b): string
    {
        $product = BigInt::mul($a, $b);
        if (! BigInt::fitsI128($product)) {
            throw FxError::Overflow->exception();
        }

        return $product;
    }

    /** `10^exponent`, or `overflow`. */
    public static function pow10(int $exponent): string
    {
        if ($exponent > 38) {
            throw FxError::Overflow->exception();
        }

        return BigInt::pow10($exponent);
    }

    /**
     * A fraction in lowest terms with a positive denominator.
     *
     * @return array{0: string, 1: string}
     */
    public static function reduce(string $numerator, string $denominator): array
    {
        $divisor = BigInt::gcd($numerator, $denominator);
        $n = BigInt::div($numerator, $divisor);
        $d = BigInt::div($denominator, $divisor);
        if (BigInt::isNegative($d)) {
            return [BigInt::neg($n), BigInt::neg($d)];
        }

        return [$n, $d];
    }

    /**
     * Multiply two reduced fractions, reducing crosswise first to stay in range.
     *
     * @param  array{0: string, 1: string}  $a
     * @param  array{0: string, 1: string}  $b
     * @return array{0: string, 1: string}
     */
    public static function mulFrac(array $a, array $b): array
    {
        [$an, $ad] = $a;
        [$bn, $bd] = $b;
        $g1 = BigInt::gcd($an, $bd);
        $g2 = BigInt::gcd($bn, $ad);
        $numerator = self::mul(BigInt::div($an, $g1), BigInt::div($bn, $g2));
        $denominator = self::mul(BigInt::div($ad, $g2), BigInt::div($bd, $g1));

        return self::reduce($numerator, $denominator);
    }

    /**
     * Round `numerator / denominator` (denominator > 0) to an integer.
     *
     * @throws EgypayException `fx` (`rounding_necessary`)
     */
    public static function round(string $numerator, string $denominator, Rounding $mode): string
    {
        [$quotient, $remainder] = BigInt::divEuclid($numerator, $denominator);
        if ($remainder === '0') {
            return $quotient;
        }
        $negative = BigInt::isNegative($numerator);
        $ceiling = BigInt::add($quotient, '1');
        $towardZero = $negative ? $ceiling : $quotient;
        $away = $negative ? $quotient : $ceiling;
        $half = BigInt::cmp(BigInt::mul($remainder, '2'), $denominator);

        return match ($mode) {
            Rounding::Floor => $quotient,
            Rounding::Ceiling => $ceiling,
            Rounding::Down => $towardZero,
            Rounding::Up => $away,
            Rounding::Unnecessary => throw FxError::RoundingNecessary->exception(),
            Rounding::HalfUp, Rounding::HalfDown, Rounding::HalfEven => match (true) {
                $half < 0 => $quotient,
                $half > 0 => $ceiling,
                $mode === Rounding::HalfUp => $away,
                $mode === Rounding::HalfDown => $towardZero,
                default => BigInt::isEven($quotient) ? $quotient : $ceiling,
            },
        };
    }
}
