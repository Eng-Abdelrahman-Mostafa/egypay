<?php

declare(strict_types=1);

namespace Egypay\Payouts;

use Egypay\Money\Money;

/** Where a payout goes. The destination is stored encrypted and masked everywhere else. */
final class PayoutRequest
{
    public ?string $recipientName = null;

    /** @var array<string, mixed> driver-specific fields (bank code, …) */
    public array $options = [];

    /**
     * @param  string  $method  `wallet`, `bank`, `card`, `instapay`, … (the driver decides)
     * @param  string  $destination  the recipient's account: wallet number, IBAN, card token
     * @param  string  $idempotencyKey  the same key returns the first payout
     */
    public function __construct(
        public Money $amount,
        public string $method,
        public string $destination,
        public string $idempotencyKey,
    ) {}

    public static function make(Money $amount, string $method, string $destination, string $idempotencyKey): self
    {
        return new self($amount, $method, $destination, $idempotencyKey);
    }

    /** Set the recipient's name. */
    public function recipientName(string $name): self
    {
        $this->recipientName = $name;

        return $this;
    }

    /** A masked destination for display: `…` and its last four characters. */
    public static function hint(string $destination): string
    {
        return '…'.mb_substr($destination, max(0, mb_strlen($destination) - 4));
    }

    public function __debugInfo(): array
    {
        return [
            'amount' => $this->amount,
            'method' => $this->method,
            'destination' => self::hint($this->destination),
            'idempotency_key' => $this->idempotencyKey,
        ];
    }
}
