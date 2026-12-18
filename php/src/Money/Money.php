<?php

declare(strict_types=1);

namespace Egypay\Money;

use Egypay\Exceptions\EgypayException;
use JsonSerializable;
use Stringable;

/** An amount in integer minor units of a currency (R8). Never a float. */
final class Money implements JsonSerializable, Stringable
{
    public function __construct(public readonly int $minor, public readonly Currency $currency) {}

    public static function of(int $minor, string|Currency $currency): self
    {
        return new self($minor, $currency instanceof Currency ? $currency : Currency::of($currency));
    }

    public static function egp(int $piasters): self
    {
        return new self($piasters, Currency::egp());
    }

    /** A decimal major-unit amount → minor units; more fraction digits than the exponent is refused, never rounded. */
    public static function fromDecimal(string $amount, string|Currency $currency): self
    {
        $currency = $currency instanceof Currency ? $currency : Currency::of($currency);
        $invalid = fn () => EgypayException::invalidRequest("`{$amount}` is not a valid {$currency->code} amount");
        $text = trim($amount);
        $negative = str_starts_with($text, '-');
        $digits = $negative ? substr($text, 1) : $text;
        [$whole, $fraction] = str_contains($digits, '.') ? explode('.', $digits, 2) : [$digits, ''];
        if (($whole === '' && $fraction === '') || ($whole !== '' && ! ctype_digit($whole)) || ($fraction !== '' && ! ctype_digit($fraction))) {
            throw $invalid();
        }
        $exponent = $currency->exponent();
        $trimmed = rtrim($fraction, '0');
        if (strlen($trimmed) > $exponent) {
            throw $invalid();
        }
        $padded = str_pad($trimmed, $exponent, '0');
        $whole = ltrim($whole, '0');
        // i64 bounds: refuse anything that would overflow.
        $text = ($whole === '' ? '0' : $whole).$padded;
        $text = ltrim($text, '0');
        if ($text === '') {
            $text = '0';
        }
        if (strlen($text) > 19 || (strlen($text) === 19 && strcmp($text, '9223372036854775807') > 0)) {
            throw $invalid();
        }
        $minor = (int) $text;

        return new self($negative ? -$minor : $minor, $currency);
    }

    /** A provider's JSON amount in major units (a string or a number). */
    public static function fromJsonMajor(mixed $value, string|Currency $currency): self
    {
        return match (true) {
            is_string($value) => self::fromDecimal($value, $currency),
            is_int($value) => self::fromDecimal((string) $value, $currency),
            is_float($value) => self::fromDecimal(self::floatText($value), $currency),
            default => throw EgypayException::invalidRequest('`'.json_encode($value).'` is not an amount'),
        };
    }

    private static function floatText(float $value): string
    {
        $text = json_encode($value, JSON_PRESERVE_ZERO_FRACTION);
        if ($text === false) {
            return 'NaN';
        }
        if (str_contains($text, 'e') || str_contains($text, 'E')) {
            // serde prints exponents too; they are not valid decimal amounts.
            return $text;
        }

        return $text;
    }

    /** The decimal string providers take (always the exponent's digits). */
    public function toDecimal(): string
    {
        $exponent = $this->currency->exponent();
        $sign = $this->minor < 0 ? '-' : '';
        $absolute = $this->minor === PHP_INT_MIN ? '9223372036854775808' : (string) abs($this->minor);
        if ($exponent === 0) {
            return $sign.$absolute;
        }
        $absolute = str_pad($absolute, $exponent + 1, '0', STR_PAD_LEFT);

        return $sign.substr($absolute, 0, -$exponent).'.'.substr($absolute, -$exponent);
    }

    public function isZero(): bool
    {
        return $this->minor === 0;
    }

    public function plus(self $other): self
    {
        $this->sameCurrency($other);
        $b = $other->minor;
        if (($b > 0 && $this->minor > PHP_INT_MAX - $b) || ($b < 0 && $this->minor < PHP_INT_MIN - $b)) {
            throw EgypayException::invalidRequest('amount overflow');
        }

        return new self($this->minor + $b, $this->currency);
    }

    public function minus(self $other): self
    {
        $this->sameCurrency($other);
        $b = $other->minor;
        if (($b < 0 && $this->minor > PHP_INT_MAX + $b) || ($b > 0 && $this->minor < PHP_INT_MIN + $b)) {
            throw EgypayException::invalidRequest('amount overflow');
        }
        $difference = $this->minor - $b;

        return new self($difference, $this->currency);
    }

    public function withMinor(int $minor): self
    {
        return new self($minor, $this->currency);
    }

    public function equals(self $other): bool
    {
        return $this->minor === $other->minor && $this->currency->equals($other->currency);
    }

    private function sameCurrency(self $other): void
    {
        if (! $this->currency->equals($other->currency)) {
            throw EgypayException::invalidRequest("cannot combine {$this->currency} with {$other->currency}");
        }
    }

    /** @return array{minor: int, currency: string} */
    public function toArray(): array
    {
        return ['minor' => $this->minor, 'currency' => $this->currency->code];
    }

    /** @param  array{minor: int|string, currency: string}|array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $minor = $value['minor'] ?? null;
        if (is_string($minor) && preg_match('/^-?\d+$/', $minor)) {
            $minor = (int) $minor;
        }
        if (! is_int($minor) || ! is_string($value['currency'] ?? null)) {
            throw EgypayException::invalidRequest('money needs an integer `minor` and a `currency`');
        }

        return self::of($minor, $value['currency']);
    }

    /** @return array{minor: int, currency: string} */
    public function jsonSerialize(): array
    {
        return $this->toArray();
    }

    public function __toString(): string
    {
        return $this->toDecimal().' '.$this->currency->code;
    }
}
