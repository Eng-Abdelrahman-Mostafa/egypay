<?php

declare(strict_types=1);

namespace Egypay;

use Egypay\Exceptions\EgypayException;
use Stringable;

/**
 * A normalised payment method (R6): `card`, `wallet` (provider: vodafone_cash, orange_cash,
 * etisalat_cash, we_pay, any), `fawry_reference`, `kiosk` (network: aman, masary, any), `bnpl`
 * (provider: valu, souhoola, shahry, sympl, halan, contact, any), `bank_installments`, `meeza`,
 * `apple_pay`, `instapay`, `paypal`, `google_pay`, `link`, or `other` (value).
 */
final class PaymentMethod implements Stringable
{
    public const TYPES = ['card', 'wallet', 'fawry_reference', 'kiosk', 'bnpl', 'bank_installments', 'meeza', 'apple_pay', 'instapay', 'paypal', 'google_pay', 'link', 'other'];

    public const WALLETS = ['vodafone_cash', 'orange_cash', 'etisalat_cash', 'we_pay', 'any'];

    public const KIOSKS = ['aman', 'masary', 'any'];

    public const BNPL = ['valu', 'souhoola', 'shahry', 'sympl', 'halan', 'contact', 'any'];

    private function __construct(public readonly string $type, public readonly ?string $detail = null) {}

    public static function card(): self
    {
        return new self('card');
    }

    public static function wallet(string $provider = 'any'): self
    {
        return new self('wallet', $provider);
    }

    public static function fawryReference(): self
    {
        return new self('fawry_reference');
    }

    public static function kiosk(string $network = 'any'): self
    {
        return new self('kiosk', $network);
    }

    public static function bnpl(string $provider = 'any'): self
    {
        return new self('bnpl', $provider);
    }

    public static function bankInstallments(): self
    {
        return new self('bank_installments');
    }

    public static function meeza(): self
    {
        return new self('meeza');
    }

    public static function applePay(): self
    {
        return new self('apple_pay');
    }

    public static function instaPay(): self
    {
        return new self('instapay');
    }

    public static function payPal(): self
    {
        return new self('paypal');
    }

    public static function googlePay(): self
    {
        return new self('google_pay');
    }

    public static function link(): self
    {
        return new self('link');
    }

    public static function other(string $value): self
    {
        return new self('other', $value);
    }

    public static function valu(): self
    {
        return self::bnpl('valu');
    }

    public static function vodafoneCash(): self
    {
        return self::wallet('vodafone_cash');
    }

    public static function aman(): self
    {
        return self::kiosk('aman');
    }

    public static function masary(): self
    {
        return self::kiosk('masary');
    }

    /** The method's kind (its `type`). */
    public function kind(): string
    {
        return $this->type;
    }

    public function isReferenceCode(): bool
    {
        return $this->type === 'fawry_reference' || $this->type === 'kiosk';
    }

    public function equals(self $other): bool
    {
        return $this->type === $other->type && $this->detail === $other->detail;
    }

    /** @return array<string, string> */
    public function toArray(): array
    {
        return match ($this->type) {
            'wallet', 'bnpl' => ['type' => $this->type, 'provider' => (string) $this->detail],
            'kiosk' => ['type' => 'kiosk', 'network' => (string) $this->detail],
            'other' => ['type' => 'other', 'value' => (string) $this->detail],
            default => ['type' => $this->type],
        };
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $type = $value['type'] ?? null;
        $detail = fn (string $key, array $allowed) => in_array($value[$key] ?? null, $allowed, true)
            ? (string) $value[$key]
            : throw EgypayException::invalidRequest("unknown {$type} {$key}");

        return match ($type) {
            'wallet' => new self('wallet', $detail('provider', self::WALLETS)),
            'bnpl' => new self('bnpl', $detail('provider', self::BNPL)),
            'kiosk' => new self('kiosk', $detail('network', self::KIOSKS)),
            'other' => new self('other', (string) ($value['value'] ?? '')),
            default => is_string($type) && in_array($type, self::TYPES, true)
                ? new self($type)
                : throw EgypayException::invalidRequest('`'.json_encode($type).'` is not a payment method'),
        };
    }

    /** `card`, `wallet:vodafone_cash`, `kiosk:aman`, `bnpl:valu`, `other:<value>`. */
    public function __toString(): string
    {
        return $this->detail === null ? $this->type : $this->type.':'.$this->detail;
    }

    /** Parse the string form (`wallet:vodafone_cash`, or a bare kind). */
    public static function parse(string $value): self
    {
        [$type, $detail] = str_contains($value, ':') ? explode(':', $value, 2) : [$value, null];

        return match ($type) {
            'wallet', 'bnpl' => self::fromArray(['type' => $type, 'provider' => $detail ?? 'any']),
            'kiosk' => self::fromArray(['type' => $type, 'network' => $detail ?? 'any']),
            'other' => self::other((string) $detail),
            default => self::fromArray(['type' => $type]),
        };
    }
}
