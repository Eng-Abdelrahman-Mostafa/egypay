<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Money\Money;

final class RefundRequest
{
    public string $refundReference;

    public function __construct(public Money $amount, public ?string $reason = null, ?string $refundReference = null)
    {
        $this->refundReference = $refundReference ?? 'ref_'.substr(CheckoutRequest::newReference(), 4);
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self(Money::fromArray((array) $value['amount']), isset($value['reason']) ? (string) $value['reason'] : null, (string) $value['refund_reference']);
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return ['amount' => $this->amount->toArray(), 'reason' => $this->reason, 'refund_reference' => $this->refundReference];
    }
}
