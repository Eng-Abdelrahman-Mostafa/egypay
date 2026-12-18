<?php

declare(strict_types=1);

namespace Egypay\Money;

use Egypay\Exceptions\EgypayException;
use Stringable;

/** An ISO 4217 currency code with its minor-unit exponent (R8). */
final class Currency implements Stringable
{
    private const NUMERIC = [
        'EGP' => 818, 'USD' => 840, 'EUR' => 978, 'GBP' => 826, 'SAR' => 682, 'AED' => 784,
        'KWD' => 414, 'QAR' => 634, 'OMR' => 512, 'BHD' => 48, 'JOD' => 400,
    ];

    private function __construct(public readonly string $code) {}

    public static function of(string $code): self
    {
        $trimmed = trim($code);
        if (strlen($trimmed) !== 3 || ! ctype_alpha($trimmed)) {
            throw EgypayException::invalidRequest("`{$code}` is not an ISO 4217 currency code");
        }

        return new self(strtoupper($trimmed));
    }

    public static function egp(): self
    {
        return new self('EGP');
    }

    public function exponent(): int
    {
        return match ($this->code) {
            'BHD', 'IQD', 'JOD', 'KWD', 'LYD', 'OMR', 'TND' => 3,
            'BIF', 'CLP', 'DJF', 'GNF', 'ISK', 'JPY', 'KMF', 'KRW', 'PYG', 'RWF', 'UGX', 'VND', 'VUV', 'XAF', 'XOF', 'XPF' => 0,
            default => 2,
        };
    }

    public function numeric(): ?int
    {
        return self::NUMERIC[$this->code] ?? null;
    }

    public static function fromNumeric(int $numeric): ?self
    {
        $code = array_search($numeric, self::NUMERIC, true);

        return $code === false ? null : new self($code);
    }

    public function equals(self $other): bool
    {
        return $this->code === $other->code;
    }

    public function __toString(): string
    {
        return $this->code;
    }
}
