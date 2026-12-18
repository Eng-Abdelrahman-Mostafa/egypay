<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Money\Money;

/**
 * Exact rational conversion with a single rounding:
 * `round(base × rate/per × 10^(exp(to) − exp(from)) × (10000 + markup)/10000 / step) × step`.
 * Arithmetic is on 64-bit integers; a value that doesn't fit fails with `overflow`.
 */
final class ExactFxConverter implements FxConverter
{
    public function convert(Money $base, FxRate $rate, string $rounding, int $markupBps, int $step): Money
    {
        if (! $rate->from->equals($base->currency)) {
            throw new FxConversionFailed('currency_mismatch');
        }
        $ratio = $rate->from->equals($rate->to) && $rate->rate === $rate->per ? [1, 1] : self::ratio($rate);
        $shift = $rate->to->exponent() - $base->currency->exponent();
        $scale = self::pow10(abs($shift));
        $exact = [$base->minor, 1];
        $exact = self::mulFrac($exact, $ratio);
        $exact = self::mulFrac($exact, $shift >= 0 ? [$scale, 1] : [1, $scale]);
        $exact = self::mulFrac($exact, self::reduce(10_000 + $markupBps, 10_000));
        $step = max(1, $step);
        $exact = self::mulFrac($exact, [1, $step]);
        $minor = self::mul(self::round($exact[0], $exact[1], $rounding), $step);
        if ($base->minor > 0 && $minor < 1) {
            throw new FxConversionFailed('amount_too_small');
        }

        return new Money($minor, $rate->to);
    }

    /** @return array{int, int} */
    private static function ratio(FxRate $rate): array
    {
        $value = self::decimal($rate->rate);
        $per = self::decimal($rate->per);
        if ($value === null || $per === null || $value[0] <= 0 || $per[0] <= 0) {
            throw new FxConversionFailed('invalid_rate');
        }

        return self::reduce(self::mul($value[0], self::pow10($per[1])), self::mul($per[0], self::pow10($value[1])));
    }

    /**
     * `[mantissa, scale]` of an exact decimal.
     *
     * @return array{int, int}|null
     */
    private static function decimal(string $text): ?array
    {
        if (preg_match('/^(-?)(\d*)(?:\.(\d*))?$/D', trim($text), $match) !== 1) {
            return null;
        }
        $whole = $match[2];
        $fraction = $match[3] ?? '';
        if ($whole === '' && $fraction === '') {
            return null;
        }
        $mantissa = 0;
        foreach (str_split($whole.$fraction) as $digit) {
            $mantissa = self::add(self::mul($mantissa, 10), (int) $digit);
        }

        return [$match[1] === '-' ? -$mantissa : $mantissa, strlen($fraction)];
    }

    private static function pow10(int $exponent): int
    {
        $out = 1;
        for ($i = 0; $i < $exponent; $i++) {
            $out = self::mul($out, 10);
        }

        return $out;
    }

    private static function mul(int $a, int $b): int
    {
        if ($a === PHP_INT_MIN || $b === PHP_INT_MIN || ($a !== 0 && abs($b) > intdiv(PHP_INT_MAX, abs($a)))) {
            throw new FxConversionFailed('overflow');
        }

        return $a * $b;
    }

    private static function add(int $a, int $b): int
    {
        if (($b > 0 && $a > PHP_INT_MAX - $b) || ($b < 0 && $a < PHP_INT_MIN - $b)) {
            throw new FxConversionFailed('overflow');
        }

        return $a + $b;
    }

    private static function gcd(int $a, int $b): int
    {
        $a = abs($a);
        $b = abs($b);
        while ($b !== 0) {
            [$a, $b] = [$b, $a % $b];
        }

        return max($a, 1);
    }

    /** @return array{int, int} */
    private static function reduce(int $numerator, int $denominator): array
    {
        $divisor = self::gcd($numerator, $denominator);
        $n = intdiv($numerator, $divisor);
        $d = intdiv($denominator, $divisor);

        return $d < 0 ? [-$n, -$d] : [$n, $d];
    }

    /**
     * @param  array{int, int}  $a
     * @param  array{int, int}  $b
     * @return array{int, int}
     */
    private static function mulFrac(array $a, array $b): array
    {
        $g1 = self::gcd($a[0], $b[1]);
        $g2 = self::gcd($b[0], $a[1]);

        return self::reduce(
            self::mul(intdiv($a[0], $g1), intdiv($b[0], $g2)),
            self::mul(intdiv($a[1], $g2), intdiv($b[1], $g1)),
        );
    }

    /** Round `numerator / denominator` (denominator > 0) to an integer. */
    private static function round(int $numerator, int $denominator, string $mode): int
    {
        $remainder = $numerator % $denominator;
        if ($remainder < 0) {
            $remainder += $denominator;
        }
        $quotient = intdiv($numerator - $remainder, $denominator);
        if ($remainder === 0) {
            return $quotient;
        }
        $negative = $numerator < 0;
        $ceiling = $quotient + 1;
        $towardZero = $negative ? $ceiling : $quotient;
        $away = $negative ? $quotient : $ceiling;
        $half = ($remainder * 2) <=> $denominator;

        return match ($mode) {
            'floor' => $quotient,
            'ceiling' => $ceiling,
            'down' => $towardZero,
            'up' => $away,
            'unnecessary' => throw new FxConversionFailed('rounding_necessary'),
            default => match ($half) {
                -1 => $quotient,
                1 => $ceiling,
                default => match ($mode) {
                    'half_down' => $towardZero,
                    'half_even' => $quotient % 2 === 0 ? $quotient : $ceiling,
                    default => $away,
                },
            },
        };
    }
}
