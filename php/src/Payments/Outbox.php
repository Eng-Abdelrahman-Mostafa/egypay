<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Source;
use Egypay\Store\Store;

/**
 * The outbox rows one settlement transaction wrote, delivered after it commits.
 *
 * Each change of a payment writes one `payment_outbox` row keyed by the history row of the change
 * (`(tenant_id, dedupe_key)` is unique), so a change is recorded exactly once however many
 * webhooks, inquiries or workers report it. Kinds: `status_changed`, `amount_mismatch`,
 * `needs_review` and `mirror` (sync a payment the central application collected into the
 * beneficiary tenant's payments).
 */
final class Outbox
{
    public const STALE_CLAIM_SECONDS = 300;

    public const MAX_ATTEMPTS = 25;

    /** @var list<int> */
    private array $ids = [];

    /** @return list<int> */
    public function ids(): array
    {
        return $this->ids;
    }

    /** @param  array<string, mixed>  $payload */
    private function write(PaymentTransaction $payment, string $kind, string $dedupeKey, array $payload): void
    {
        $id = Store::insertOutbox($payment->tenantId, $payment->id, $kind, $dedupeKey, $payload);
        if ($id !== null) {
            $this->ids[] = $id;
        }
    }

    public function statusChanged(PaymentTransaction $payment, PaymentStatus $from, Source $source, ?Money $refunded, ?string $refundReference, int $history): void
    {
        $this->write($payment, 'status_changed', "change:{$history}", [
            'from' => $from->value,
            'to' => $payment->status->value,
            'source' => $source->value,
            'refunded_minor' => $refunded?->minor,
            'refund_reference' => $refundReference,
        ]);
        $this->mirror($payment, $history);
    }

    public function mirror(PaymentTransaction $payment, int $history): void
    {
        if ($payment->beneficiaryId === '' || $payment->isMirror()) {
            return;
        }
        $this->write($payment, 'mirror', "mirror:{$history}", ['beneficiary_id' => $payment->beneficiaryId]);
    }

    public function mismatch(PaymentTransaction $payment, Update $update, int $history): void
    {
        $this->write($payment, 'amount_mismatch', "mismatch:{$history}", [
            'received_minor' => $update->amount?->minor,
            'received_currency' => $update->amount?->currency->code,
            'reported_status' => $update->status->value,
            'source' => $update->source->value,
        ]);
    }

    public function review(PaymentTransaction $payment, string $reason, int $history): void
    {
        $this->write($payment, 'needs_review', "review:{$history}", ['reason' => $reason]);
    }
}
