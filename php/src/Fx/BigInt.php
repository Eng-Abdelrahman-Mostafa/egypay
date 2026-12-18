<?php

declare(strict_types=1);

namespace Egypay\Fx;

use InvalidArgumentException;

/**
 * Exact signed integers of any size as normalised decimal strings (`"-123"`, `"0"`), for the
 * conversions and fees that need more than 64 bits. Needs neither bcmath nor gmp.
 *
 * @internal
 */
final class BigInt
{
    /** The largest i128, the bound the exact arithmetic stays within. */
    public const I128_MAX = '170141183460469231731687303715884105727';

    public const I128_MIN = '-170141183460469231731687303715884105728';

    public const I64_MAX = '9223372036854775807';

    public const I64_MIN = '-9223372036854775808';

    /** A normalised integer from an int or a decimal integer string. */
    public static function of(int|string $value): string
    {
        if (is_int($value)) {
            return (string) $value;
        }
        if (preg_match('/^(-?)(\d+)$/', $value, $match) !== 1) {
            throw new InvalidArgumentException("`{$value}` is not an integer");
        }
        $digits = ltrim($match[2], '0');
        if ($digits === '') {
            return '0';
        }

        return $match[1].$digits;
    }

    public static function isNegative(string $a): bool
    {
        return $a[0] === '-';
    }

    public static function isZero(string $a): bool
    {
        return $a === '0';
    }

    public static function abs(string $a): string
    {
        return self::isNegative($a) ? substr($a, 1) : $a;
    }

    public static function neg(string $a): string
    {
        if ($a === '0') {
            return '0';
        }

        return self::isNegative($a) ? substr($a, 1) : '-'.$a;
    }

    /** -1, 0 or 1. */
    public static function cmp(string $a, string $b): int
    {
        $negativeA = self::isNegative($a);
        $negativeB = self::isNegative($b);
        if ($negativeA !== $negativeB) {
            return $negativeA ? -1 : 1;
        }
        $order = self::cmpAbs(self::abs($a), self::abs($b));

        return $negativeA ? -$order : $order;
    }

    public static function max(string $a, string $b): string
    {
        return self::cmp($a, $b) >= 0 ? $a : $b;
    }

    public static function min(string $a, string $b): string
    {
        return self::cmp($a, $b) <= 0 ? $a : $b;
    }

    public static function add(string $a, string $b): string
    {
        $negativeA = self::isNegative($a);
        $negativeB = self::isNegative($b);
        if ($negativeA === $negativeB) {
            $sum = self::addAbs(self::abs($a), self::abs($b));

            return $negativeA ? self::neg($sum) : $sum;
        }
        $absA = self::abs($a);
        $absB = self::abs($b);
        $order = self::cmpAbs($absA, $absB);
        if ($order === 0) {
            return '0';
        }
        if ($order > 0) {
            $difference = self::subAbs($absA, $absB);

            return $negativeA ? self::neg($difference) : $difference;
        }
        $difference = self::subAbs($absB, $absA);

        return $negativeB ? self::neg($difference) : $difference;
    }

    public static function sub(string $a, string $b): string
    {
        return self::add($a, self::neg($b));
    }

    public static function mul(string $a, string $b): string
    {
        if ($a === '0' || $b === '0') {
            return '0';
        }
        $product = self::mulAbs(self::abs($a), self::abs($b));

        return self::isNegative($a) !== self::isNegative($b) ? self::neg($product) : $product;
    }

    /**
     * Floor division: `[q, r]` with `a = q × d + r` and `0 ≤ r < |d|` for `d > 0` (Rust's
     * `div_euclid` / `rem_euclid`).
     *
     * @return array{0: string, 1: string}
     */
    public static function divEuclid(string $a, string $d): array
    {
        if ($d === '0') {
            throw new InvalidArgumentException('division by zero');
        }
        [$quotient, $remainder] = self::divModAbs(self::abs($a), self::abs($d));
        if (self::isNegative($a) && $remainder !== '0') {
            $quotient = self::addAbs($quotient, '1');
            $remainder = self::subAbs(self::abs($d), $remainder);
        }
        $negative = self::isNegative($a) !== self::isNegative($d);

        return [$negative ? self::neg($quotient) : $quotient, $remainder];
    }

    /** Division truncating toward zero (exact divisions). */
    public static function div(string $a, string $d): string
    {
        if ($d === '0') {
            throw new InvalidArgumentException('division by zero');
        }
        [$quotient] = self::divModAbs(self::abs($a), self::abs($d));

        return self::isNegative($a) !== self::isNegative($d) ? self::neg($quotient) : $quotient;
    }

    /** The greatest common divisor of the absolute values, at least 1. */
    public static function gcd(string $a, string $b): string
    {
        $a = self::abs($a);
        $b = self::abs($b);
        while ($b !== '0') {
            [, $remainder] = self::divModAbs($a, $b);
            [$a, $b] = [$b, $remainder];
        }

        return self::cmpAbs($a, '1') < 0 ? '1' : $a;
    }

    public static function isEven(string $a): bool
    {
        return ((int) $a[strlen($a) - 1]) % 2 === 0;
    }

    public static function pow10(int $exponent): string
    {
        return $exponent === 0 ? '1' : '1'.str_repeat('0', $exponent);
    }

    public static function fitsI128(string $a): bool
    {
        return self::cmp($a, self::I128_MIN) >= 0 && self::cmp($a, self::I128_MAX) <= 0;
    }

    public static function fitsI64(string $a): bool
    {
        return self::cmp($a, self::I64_MIN) >= 0 && self::cmp($a, self::I64_MAX) <= 0;
    }

    /** The value as a PHP int (the caller checked it fits in 64 bits). */
    public static function toInt(string $a): int
    {
        return (int) $a;
    }

    private static function cmpAbs(string $a, string $b): int
    {
        if (strlen($a) !== strlen($b)) {
            return strlen($a) < strlen($b) ? -1 : 1;
        }

        return strcmp($a, $b) <=> 0;
    }

    private static function addAbs(string $a, string $b): string
    {
        $out = '';
        $carry = 0;
        $i = strlen($a) - 1;
        $j = strlen($b) - 1;
        while ($i >= 0 || $j >= 0 || $carry > 0) {
            $sum = $carry + ($i >= 0 ? (int) $a[$i] : 0) + ($j >= 0 ? (int) $b[$j] : 0);
            $out = ($sum % 10).$out;
            $carry = intdiv($sum, 10);
            $i--;
            $j--;
        }

        return self::of($out);
    }

    /** `a - b` for `a ≥ b ≥ 0`. */
    private static function subAbs(string $a, string $b): string
    {
        $out = '';
        $borrow = 0;
        $j = strlen($b) - 1;
        for ($i = strlen($a) - 1; $i >= 0; $i--, $j--) {
            $digit = (int) $a[$i] - $borrow - ($j >= 0 ? (int) $b[$j] : 0);
            $borrow = $digit < 0 ? 1 : 0;
            $out = ($digit + 10 * $borrow).$out;
        }

        return self::of($out);
    }

    private static function mulAbs(string $a, string $b): string
    {
        $digitsA = array_map('intval', str_split(strrev($a)));
        $digitsB = array_map('intval', str_split(strrev($b)));
        $result = array_fill(0, count($digitsA) + count($digitsB), 0);
        foreach ($digitsA as $i => $x) {
            $carry = 0;
            foreach ($digitsB as $j => $y) {
                $value = $result[$i + $j] + $x * $y + $carry;
                $result[$i + $j] = $value % 10;
                $carry = intdiv($value, 10);
            }
            $k = $i + count($digitsB);
            while ($carry > 0) {
                $value = $result[$k] + $carry;
                $result[$k] = $value % 10;
                $carry = intdiv($value, 10);
                $k++;
            }
        }

        return self::of(strrev(implode('', $result)));
    }

    /**
     * Long division of non-negative integers.
     *
     * @return array{0: string, 1: string}
     */
    private static function divModAbs(string $a, string $d): array
    {
        if (self::cmpAbs($a, $d) < 0) {
            return ['0', $a];
        }
        $quotient = '';
        $remainder = '0';
        $length = strlen($a);
        for ($i = 0; $i < $length; $i++) {
            $remainder = self::of($remainder.$a[$i]);
            $digit = 0;
            while (self::cmpAbs($remainder, $d) >= 0) {
                $remainder = self::subAbs($remainder, $d);
                $digit++;
            }
            $quotient .= $digit;
        }

        return [self::of($quotient), $remainder];
    }
}
