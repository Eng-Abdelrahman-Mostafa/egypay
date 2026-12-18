<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Checkout\CheckoutAction;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\PaymentRef;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Tenancy\Owner;
use Illuminate\Support\Carbon;

/** A stored payment (`payment_transactions`). */
final class PaymentTransaction
{
    /**
     * @param  array<string, mixed>|null  $customer
     * @param  array<string, mixed>  $metadata
     */
    public function __construct(
        public int $id,
        public string $tenantId,
        public string $provider,
        public string $driver,
        public string $reference,
        public ?string $providerReference,
        public ?string $transactionId,
        public ?string $idempotencyKey,
        public Money $amount,
        public Money $refunded,
        public PaymentStatus $status,
        public ?string $rawStatus,
        public ?PaymentMethod $method,
        public ?string $description,
        public ?CheckoutAction $action,
        public ?array $customer,
        public array $metadata,
        public mixed $rawRequest,
        public mixed $rawResponse,
        public ?string $lastError,
        public ?Carbon $authorizedAt,
        public ?Carbon $paidAt,
        public ?Carbon $failedAt,
        public ?Carbon $refundedAt,
        public ?Carbon $voidedAt,
        public ?Carbon $expiredAt,
        public ?Carbon $cancelledAt,
        public ?Carbon $createdAt,
        public ?Carbon $updatedAt,
        public ?int $intentId = null,
        public string $collector = '',
        public string $beneficiaryId = '',
        public ?string $mirrorOf = null,
        public bool $needsReview = false,
        public ?string $reviewReason = null,
        public ?Money $paid = null,
        public ?Money $baseAmount = null,
        public ?int $fxQuoteId = null,
        public ?string $routingRule = null,
        public ?Money $settled = null,
        public ?string $payerCountry = null,
        public ?Money $customerPaid = null,
        public ?Carbon $completionRequestedAt = null,
        public ?string $fingerprint = null,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);
        $currency = Currency::of(Row::str($row, 'currency'));
        $status = PaymentStatus::tryFrom(Row::str($row, 'status'))
            ?? throw EgypayException::framework('unknown stored payment status `'.Row::str($row, 'status').'`');
        $method = Row::json($row, 'method');
        $action = Row::json($row, 'action');
        $customer = Row::json($row, 'customer');
        $metadata = Row::json($row, 'metadata');
        $paid = Row::optInt($row, 'paid_minor');

        return new self(
            id: Row::int($row, 'id'),
            tenantId: Row::str($row, 'tenant_id'),
            provider: Row::str($row, 'provider'),
            driver: Row::str($row, 'driver'),
            reference: Row::str($row, 'reference'),
            providerReference: Row::optStr($row, 'provider_reference'),
            transactionId: Row::optStr($row, 'transaction_id'),
            idempotencyKey: Row::optStr($row, 'idempotency_key'),
            amount: new Money(Row::int($row, 'amount_minor'), $currency),
            refunded: new Money(Row::int($row, 'refunded_minor'), $currency),
            status: $status,
            rawStatus: Row::optStr($row, 'raw_status'),
            method: is_array($method) ? self::tryMethod($method) : null,
            description: Row::optStr($row, 'description'),
            action: is_array($action) ? CheckoutAction::fromArray($action) : null,
            customer: is_array($customer) ? $customer : null,
            metadata: is_array($metadata) ? $metadata : [],
            rawRequest: Row::json($row, 'raw_request'),
            rawResponse: Row::json($row, 'raw_response'),
            lastError: Row::optStr($row, 'last_error'),
            authorizedAt: Row::time($row, 'authorized_at'),
            paidAt: Row::time($row, 'paid_at'),
            failedAt: Row::time($row, 'failed_at'),
            refundedAt: Row::time($row, 'refunded_at'),
            voidedAt: Row::time($row, 'voided_at'),
            expiredAt: Row::time($row, 'expired_at'),
            cancelledAt: Row::time($row, 'cancelled_at'),
            createdAt: Row::time($row, 'created_at'),
            updatedAt: Row::time($row, 'updated_at'),
            intentId: Row::optInt($row, 'intent_id'),
            collector: Row::str($row, 'collector'),
            beneficiaryId: Row::str($row, 'beneficiary_id'),
            mirrorOf: Row::optStr($row, 'mirror_of'),
            needsReview: Row::bool($row, 'needs_review'),
            reviewReason: Row::optStr($row, 'review_reason'),
            paid: $paid === null ? null : new Money($paid, $currency),
            baseAmount: self::money($row, 'base_amount_minor', 'base_currency'),
            fxQuoteId: Row::optInt($row, 'fx_quote_id'),
            routingRule: Row::optStr($row, 'routing_rule'),
            settled: self::money($row, 'settled_minor', 'settled_currency'),
            payerCountry: Row::optStr($row, 'payer_country'),
            customerPaid: self::money($row, 'customer_paid_minor', 'customer_paid_currency'),
            completionRequestedAt: Row::time($row, 'completion_requested_at'),
            fingerprint: Row::optStr($row, 'fingerprint'),
        );
    }

    /** @param  array<string, mixed>  $value */
    private static function tryMethod(array $value): ?PaymentMethod
    {
        try {
            return PaymentMethod::fromArray($value);
        } catch (\Throwable) {
            return null;
        }
    }

    /** @param  array<string, mixed>  $row */
    private static function money(array $row, string $minor, string $currency): ?Money
    {
        $amount = Row::optInt($row, $minor);
        $code = Row::optStr($row, $currency);
        if ($amount === null || $code === null) {
            return null;
        }
        try {
            return new Money($amount, Currency::of($code));
        } catch (\Throwable) {
            return null;
        }
    }

    public function owner(): Owner
    {
        return Owner::fromKey($this->tenantId);
    }

    /** Whether this is a mirror of a payment the central application collected. */
    public function isMirror(): bool
    {
        return $this->collector !== '';
    }

    /** What can still be refunded. */
    public function refundable(): Money
    {
        return new Money(max(0, $this->amount->minor - $this->refunded->minor), $this->amount->currency);
    }

    /** The reference a driver call needs. */
    public function paymentRef(): PaymentRef
    {
        $saveFor = null;
        if (($this->metadata['egypay_save_card'] ?? false) === true) {
            $id = $this->customer['id'] ?? null;
            $saveFor = is_string($id) && $id !== '' ? $id : null;
        }

        return new PaymentRef($this->reference, $this->amount, $this->providerReference, $this->transactionId, $saveFor);
    }

    /**
     * The JSON polling endpoints and frontends get: nothing secret, nothing raw.
     *
     * @return array<string, mixed>
     */
    public function toFrontend(): array
    {
        return [
            'reference' => $this->reference,
            'provider' => $this->provider,
            'status' => $this->status->value,
            'amount' => $this->amount->toDecimal(),
            'amount_minor' => $this->amount->minor,
            'refunded_minor' => $this->refunded->minor,
            'currency' => $this->amount->currency->code,
            'link' => $this->action?->link(),
            'action' => $this->action?->toArray(),
            'paid_at' => $this->paidAt?->format('Y-m-d\TH:i:s.uP'),
            'needs_review' => $this->needsReview,
        ];
    }
}
