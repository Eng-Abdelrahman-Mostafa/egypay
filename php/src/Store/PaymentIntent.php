<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Money\Currency;
use Egypay\Money\Money;
use Illuminate\Support\Carbon;

/**
 * A payment intent (`payment_intents`): what is to be paid, before and across gateways. Every
 * attempt is a payment of its own; the first paid attempt pays the intent.
 */
final class PaymentIntent
{
    /**
     * @param  string  $status  `open`, `paid` or `cancelled`
     * @param  array<string, mixed>|null  $customer
     * @param  array<string, mixed>  $metadata
     * @param  array<string, mixed>|null  $template  the checkout request every attempt starts from
     * @param  string|null  $routingDecision  the stored routing plan (JSON), when rules decided
     * @param  array<string, mixed>|null  $context  the redacted routing context
     */
    public function __construct(
        public int $id,
        public string $tenantId,
        public string $reference,
        public ?string $idempotencyKey,
        public Money $amount,
        public string $status,
        public ?string $description = null,
        public ?array $customer = null,
        public mixed $items = null,
        public array $metadata = [],
        public ?array $template = null,
        public string $beneficiaryId = '',
        public ?int $paidTransactionId = null,
        public ?Carbon $paidAt = null,
        public ?Carbon $createdAt = null,
        public ?Carbon $updatedAt = null,
        public ?string $rulesHash = null,
        public ?string $country = null,
        public ?string $routingDecision = null,
        public ?array $context = null,
        public ?string $fingerprint = null,
    ) {}

    /** @param  object|array<string, mixed>  $row */
    public static function fromRow(object|array $row): self
    {
        $row = Row::of($row);
        $customer = Row::json($row, 'customer');
        $metadata = Row::json($row, 'metadata');
        $template = Row::json($row, 'options');
        $context = Row::json($row, 'context');
        $decision = Row::optStr($row, 'routing_decision');

        return new self(
            id: Row::int($row, 'id'),
            tenantId: Row::str($row, 'tenant_id'),
            reference: Row::str($row, 'reference'),
            idempotencyKey: Row::optStr($row, 'idempotency_key'),
            amount: new Money(Row::int($row, 'amount_minor'), Currency::of(Row::str($row, 'currency'))),
            status: Row::str($row, 'status'),
            description: Row::optStr($row, 'description'),
            customer: is_array($customer) ? $customer : null,
            items: Row::json($row, 'items'),
            metadata: is_array($metadata) ? $metadata : [],
            template: is_array($template) ? $template : null,
            beneficiaryId: Row::str($row, 'beneficiary_id'),
            paidTransactionId: Row::optInt($row, 'paid_transaction_id'),
            paidAt: Row::time($row, 'paid_at'),
            createdAt: Row::time($row, 'created_at'),
            updatedAt: Row::time($row, 'updated_at'),
            rulesHash: Row::optStr($row, 'rules_hash'),
            country: Row::optStr($row, 'country'),
            routingDecision: $decision === null || trim($decision) === '' || $decision === 'null' ? null : $decision,
            context: is_array($context) ? $context : null,
            fingerprint: Row::optStr($row, 'fingerprint'),
        );
    }

    /** Whether more attempts may start (not paid, not cancelled). */
    public function isOpen(): bool
    {
        return $this->status === 'open';
    }

    /** @return array<string, mixed> the JSON a frontend reads */
    public function toFrontend(): array
    {
        return [
            'reference' => $this->reference,
            'status' => $this->status,
            'amount' => $this->amount->toDecimal(),
            'amount_minor' => $this->amount->minor,
            'currency' => $this->amount->currency->code,
        ];
    }
}
