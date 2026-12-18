<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\WebhookEvent;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Support\Json;
use Illuminate\Database\ConnectionInterface;
use Illuminate\Database\Query\Builder;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Throwable;

/**
 * The payment tables and the queries the payments layer runs, on the current default connection
 * (the storage scope's). Every lookup is scoped to an owner's `tenant_id` (`''` for central), and
 * lookups by a provider's ids are scoped to the provider too.
 */
final class Store
{
    public const TRANSACTIONS = 'payment_transactions';

    public const EVENTS = 'payment_transaction_events';

    public const REFUNDS = 'payment_refunds';

    public const RECEIPTS = 'payment_webhook_receipts';

    public const INTENTS = 'payment_intents';

    public const OUTBOX = 'payment_outbox';

    /** How many times a transaction runs when the database cancels it (deadlock, busy, …). */
    private const ATTEMPTS = 8;

    private static int $depth = 0;

    public static function connection(): ConnectionInterface
    {
        return DB::connection();
    }

    /** A query on one of the payment tables. */
    public static function table(string $name): Builder
    {
        return DB::connection()->table($name);
    }

    /** Whether egypay is inside one of its database transactions (provider calls are refused there). */
    public static function inTransaction(): bool
    {
        return self::$depth > 0;
    }

    /**
     * Run `$callback` in a database transaction on the current default connection. A database
     * that cancels it (deadlock, serialization failure, busy) runs it again from the start, at
     * the outermost level. Nested in egypay's own transaction or in the caller's (on the same
     * connection) it runs once, as a savepoint: the cancellation rolled back the caller's work
     * too, so only the outermost transaction can run again. Provider calls inside it are refused.
     *
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public static function transaction(callable $callback): mixed
    {
        $attempts = self::$depth > 0 || DB::connection()->transactionLevel() > 0 ? 1 : self::ATTEMPTS;
        for ($attempt = 1; ; $attempt++) {
            $connection = DB::connection();
            self::$depth++;
            try {
                $connection->beginTransaction();
                try {
                    $result = $callback();
                    $connection->commit();

                    return $result;
                } catch (Throwable $error) {
                    $connection->rollBack();
                    throw $error;
                }
            } catch (Throwable $error) {
                $error = EgypayException::from($error);
                if ($error->errorCode === 'database' && ($error->details['retryable'] ?? false) && $attempt < $attempts) {
                    usleep((5 * $attempt + random_int(0, 6)) * 1000);

                    continue;
                }
                throw $error;
            } finally {
                self::$depth--;
            }
        }
    }

    /** Now, with microseconds, as the timestamp columns store it. */
    public static function now(): string
    {
        return self::time(Carbon::now());
    }

    public static function time(\DateTimeInterface $at): string
    {
        return Carbon::instance($at)->format('Y-m-d H:i:s.u');
    }

    /** JSON text for a value (null for null). */
    public static function json(mixed $value): ?string
    {
        return $value === null ? null : Json::encode($value);
    }

    // -----------------------------------------------------------------------------------------
    // Transactions

    /**
     * Insert a pending transaction; null when the reference or idempotency key is taken.
     *
     * @param  array<string, mixed>|null  $customer
     * @param  array<string, mixed>  $metadata
     * @param  array<string, mixed>  $routed  base_amount_minor, base_currency, fx_quote_id, routing_rule
     */
    public static function insertTransaction(
        string $tenantId,
        string $provider,
        string $driver,
        string $reference,
        ?string $idempotencyKey,
        string $fingerprint,
        Money $amount,
        ?PaymentMethod $method,
        ?string $description,
        ?array $customer,
        array $metadata,
        ?int $intentId = null,
        string $beneficiaryId = '',
        array $routed = [],
    ): ?int {
        $now = self::now();
        $values = [
            'tenant_id' => $tenantId,
            'provider' => $provider,
            'driver' => $driver,
            'reference' => $reference,
            'idempotency_key' => $idempotencyKey,
            'fingerprint' => $fingerprint,
            'amount_minor' => $amount->minor,
            'refunded_minor' => 0,
            'currency' => $amount->currency->code,
            'status' => PaymentStatus::Pending->value,
            'method' => $method === null ? null : Json::encode($method->toArray()),
            'description' => $description,
            'customer' => self::json($customer),
            'metadata' => Json::encode(Json::map($metadata)),
            'intent_id' => $intentId,
            'collector' => '',
            'beneficiary_id' => $beneficiaryId,
            'needs_review' => false,
            'created_at' => $now,
            'updated_at' => $now,
        ] + $routed;
        if (self::table(self::TRANSACTIONS)->insertOrIgnore($values) === 0) {
            return null;
        }
        $id = self::table(self::TRANSACTIONS)->where('tenant_id', $tenantId)->where('reference', $reference)->value('id');

        return $id === null ? null : (int) $id;
    }

    private static function first(Builder $query): ?PaymentTransaction
    {
        $row = $query->first();

        return $row === null ? null : PaymentTransaction::fromRow($row);
    }

    /** A transaction by reference within an owner. */
    public static function find(string $tenantId, string $reference): ?PaymentTransaction
    {
        return self::first(self::table(self::TRANSACTIONS)->where('tenant_id', $tenantId)->where('reference', $reference));
    }

    public static function findId(int $id): ?PaymentTransaction
    {
        return self::first(self::table(self::TRANSACTIONS)->where('id', $id));
    }

    public static function findIdOrFail(int $id): PaymentTransaction
    {
        return self::findId($id) ?? throw EgypayException::notFound("payment #{$id}");
    }

    /** A transaction by id, locked for update until the surrounding transaction ends. */
    public static function lock(int $id): PaymentTransaction
    {
        return self::first(self::table(self::TRANSACTIONS)->where('id', $id)->lockForUpdate())
            ?? throw EgypayException::notFound("payment transaction #{$id}");
    }

    public static function findByIdempotencyKey(string $tenantId, string $key): ?PaymentTransaction
    {
        return self::first(self::table(self::TRANSACTIONS)->where('tenant_id', $tenantId)->where('idempotency_key', $key));
    }

    /**
     * A transaction a provider callback names, scoped to the owner and the provider, among the
     * owner's own payments (never a mirror): by reference, else provider reference, else
     * transaction id.
     */
    public static function findForProvider(string $tenantId, string $provider, ?string $reference, ?string $providerReference, ?string $transactionId): ?PaymentTransaction
    {
        $scope = fn () => self::table(self::TRANSACTIONS)->where('tenant_id', $tenantId)->where('provider', $provider)->where('collector', '');
        foreach (['reference' => $reference, 'provider_reference' => $providerReference, 'transaction_id' => $transactionId] as $column => $value) {
            if ($value !== null && $value !== '' && ($found = self::first($scope()->where($column, $value))) !== null) {
                return $found;
            }
        }

        return null;
    }

    /**
     * Update a transaction only while its status is still `$from`; false when another writer
     * changed it first.
     *
     * @param  array<string, mixed>  $values
     */
    public static function updateIfStatus(int $id, PaymentStatus $from, array $values): bool
    {
        $values['updated_at'] = self::now();

        return self::table(self::TRANSACTIONS)->where('id', $id)->where('status', $from->value)->update($values) === 1;
    }

    /** @param  array<string, mixed>  $values */
    public static function update(int $id, array $values): void
    {
        $values['updated_at'] = self::now();
        self::table(self::TRANSACTIONS)->where('id', $id)->update($values);
    }

    /** Claim the completion call of an open attempt; whether this caller won. */
    public static function claimCompletion(int $id, int $staleSeconds): bool
    {
        $now = Carbon::now();
        $stale = self::time($now->copy()->subSeconds($staleSeconds));

        return self::table(self::TRANSACTIONS)
            ->where('id', $id)
            ->whereIn('status', [PaymentStatus::Pending->value, PaymentStatus::RequiresAction->value])
            ->where(fn (Builder $query) => $query->whereNull('completion_requested_at')->orWhere('completion_requested_at', '<', $stale))
            ->update(['completion_requested_at' => self::time($now), 'updated_at' => self::time($now)]) === 1;
    }

    /** Delete a transaction row and its history (a reserved checkout that failed). */
    public static function delete(int $id): void
    {
        self::table(self::EVENTS)->where('payment_transaction_id', $id)->delete();
        self::table(self::TRANSACTIONS)->where('id', $id)->delete();
    }

    public static function deleteByIdempotencyKey(string $tenantId, string $key): void
    {
        $payment = self::findByIdempotencyKey($tenantId, $key);
        if ($payment !== null) {
            self::delete($payment->id);
        }
    }

    /** Append a history row; returns its id. */
    public static function recordEvent(int $id, ?PaymentStatus $from, PaymentStatus $to, Source $source, ?string $rawStatus, ?string $note, mixed $payload): int
    {
        $tenantId = (string) (self::table(self::TRANSACTIONS)->where('id', $id)->value('tenant_id') ?? '');

        return (int) self::table(self::EVENTS)->insertGetId([
            'tenant_id' => $tenantId,
            'payment_transaction_id' => $id,
            'from_status' => $from?->value,
            'to_status' => $to->value,
            'source' => $source->value,
            'raw_status' => $rawStatus,
            'note' => $note,
            'payload' => $payload === null ? null : Json::encode($payload),
            'created_at' => self::now(),
        ]);
    }

    /** @return list<TransactionEvent> oldest first */
    public static function events(int $id): array
    {
        return array_values(self::table(self::EVENTS)->where('payment_transaction_id', $id)->orderBy('id')->get()
            ->map(fn ($row) => TransactionEvent::fromRow($row))->all());
    }

    /**
     * Open transactions last touched before `$before` and created after `$notBefore`, least
     * recently checked first.
     *
     * @return list<PaymentTransaction>
     */
    public static function staleOpen(Carbon $before, Carbon $notBefore, int $limit, ?string $tenantId): array
    {
        $query = self::table(self::TRANSACTIONS)
            ->whereIn('status', [PaymentStatus::Pending->value, PaymentStatus::RequiresAction->value])
            ->where('updated_at', '<', self::time($before))
            ->where('created_at', '>', self::time($notBefore))
            ->where('collector', '');
        if ($tenantId !== null) {
            $query->where('tenant_id', $tenantId);
        }

        return array_values($query->orderBy('updated_at')->orderBy('id')->limit($limit)->get()
            ->map(fn ($row) => PaymentTransaction::fromRow($row))->all());
    }

    /** Mark a transaction as checked now. */
    public static function touch(int $id): void
    {
        self::update($id, []);
    }

    /** Flag a payment for review. */
    public static function flagReview(int $id, string $reason): void
    {
        self::update($id, ['needs_review' => true, 'review_reason' => $reason]);
    }

    // -----------------------------------------------------------------------------------------
    // Refunds

    /** Insert a pending refund; null when the reference or idempotency key is taken. */
    public static function insertRefund(PaymentTransaction $payment, string $refundReference, ?string $idempotencyKey, Money $amount, ?string $reason): ?PaymentRefund
    {
        $now = self::now();
        $inserted = self::table(self::REFUNDS)->insertOrIgnore([
            'payment_transaction_id' => $payment->id,
            'tenant_id' => $payment->tenantId,
            'refund_reference' => $refundReference,
            'idempotency_key' => $idempotencyKey,
            'amount_minor' => $amount->minor,
            'currency' => $amount->currency->code,
            'status' => 'pending',
            'reason' => $reason,
            'created_at' => $now,
            'updated_at' => $now,
        ]);

        return $inserted === 0 ? null : self::findRefund($payment->tenantId, $refundReference);
    }

    public static function findRefund(string $tenantId, string $refundReference): ?PaymentRefund
    {
        $row = self::table(self::REFUNDS)->where('tenant_id', $tenantId)->where('refund_reference', $refundReference)->first();

        return $row === null ? null : PaymentRefund::fromRow($row);
    }

    /** @return list<PaymentRefund> oldest first */
    public static function refunds(int $paymentId): array
    {
        return array_values(self::table(self::REFUNDS)->where('payment_transaction_id', $paymentId)->orderBy('id')->get()
            ->map(fn ($row) => PaymentRefund::fromRow($row))->all());
    }

    /** @param  array<string, mixed>  $values */
    public static function updateRefund(int $id, array $values): void
    {
        $values['updated_at'] = self::now();
        self::table(self::REFUNDS)->where('id', $id)->update($values);
    }

    // -----------------------------------------------------------------------------------------
    // Webhook receipts

    /** Store a verified webhook; false when the same event was stored before (a replay). */
    public static function insertReceipt(string $tenantId, string $provider, WebhookEvent $event, string $format): bool
    {
        $now = self::now();

        return self::table(self::RECEIPTS)->insertOrIgnore([
            'tenant_id' => $tenantId,
            'provider' => $provider,
            'event_key' => mb_substr($event->eventKey, 0, 191),
            'status' => 'received',
            'reference' => $event->reference,
            'attempts' => 0,
            'event' => Json::encode($event->toArray()),
            'format' => $format,
            'created_at' => $now,
            'updated_at' => $now,
        ]) > 0;
    }

    public static function findReceipt(string $tenantId, string $provider, string $eventKey): ?WebhookReceipt
    {
        $row = self::table(self::RECEIPTS)->where('tenant_id', $tenantId)->where('provider', $provider)
            ->where('event_key', mb_substr($eventKey, 0, 191))->first();

        return $row === null ? null : WebhookReceipt::fromRow($row);
    }

    public static function findReceiptId(int $id): ?WebhookReceipt
    {
        $row = self::table(self::RECEIPTS)->where('id', $id)->first();

        return $row === null ? null : WebhookReceipt::fromRow($row);
    }

    /** @return list<WebhookReceipt> receipts that failed (or were never processed), last touched before `$before` */
    public static function retryableReceipts(string $tenantId, Carbon $before, int $limit, int $maxAttempts): array
    {
        $at = self::time($before);

        return array_values(self::table(self::RECEIPTS)
            ->where('tenant_id', $tenantId)
            ->where(fn (Builder $query) => $query->whereIn('status', ['failed', 'received'])
                ->orWhere(fn (Builder $query) => $query->where('status', 'processing')->where('claimed_at', '<', $at)))
            ->where('updated_at', '<', $at)
            ->where('attempts', '<', $maxAttempts)
            ->orderBy('id')->limit($limit)->get()
            ->map(fn ($row) => WebhookReceipt::fromRow($row))->all());
    }

    /** Claim a receipt for processing: exactly one concurrent caller gets true. */
    public static function claimReceipt(int $id, int $staleSeconds): bool
    {
        $now = Carbon::now();
        $stale = self::time($now->copy()->subSeconds($staleSeconds));

        return self::table(self::RECEIPTS)
            ->where('id', $id)
            ->where(fn (Builder $query) => $query->whereIn('status', ['received', 'failed'])
                ->orWhere(fn (Builder $query) => $query->where('status', 'processing')->where('claimed_at', '<', $stale)))
            ->update(['status' => 'processing', 'claimed_at' => self::time($now), 'updated_at' => self::time($now)]) === 1;
    }

    public static function markReceipt(int $id, string $status, ?string $reference, ?string $error): void
    {
        $now = self::now();
        $values = ['status' => $status, 'last_error' => $error, 'updated_at' => $now];
        if ($reference !== null) {
            $values['reference'] = $reference;
        }
        if ($status === 'processed' || $status === 'ignored') {
            $values['processed_at'] = $now;
        }
        self::table(self::RECEIPTS)->where('id', $id)->update($values);
        self::table(self::RECEIPTS)->where('id', $id)->increment('attempts');
    }

    // -----------------------------------------------------------------------------------------
    // Outbox

    /** Write an outbox row; its id, or null when the same change was written before. */
    public static function insertOutbox(string $tenantId, int $paymentId, string $kind, string $dedupeKey, mixed $payload): ?int
    {
        $now = self::now();
        $inserted = self::table(self::OUTBOX)->insertOrIgnore([
            'tenant_id' => $tenantId,
            'payment_transaction_id' => $paymentId,
            'kind' => $kind,
            'dedupe_key' => $dedupeKey,
            'payload' => Json::encode($payload),
            'status' => 'pending',
            'attempts' => 0,
            'created_at' => $now,
            'updated_at' => $now,
        ]);
        if ($inserted === 0) {
            return null;
        }
        $id = self::table(self::OUTBOX)->where('tenant_id', $tenantId)->where('dedupe_key', $dedupeKey)->value('id');

        return $id === null ? null : (int) $id;
    }

    /** Claim an outbox row for delivery (exactly one caller gets it). */
    public static function claimOutbox(int $id, int $staleSeconds): ?OutboxEntry
    {
        $now = Carbon::now();
        $stale = self::time($now->copy()->subSeconds($staleSeconds));
        $claimed = self::table(self::OUTBOX)
            ->where('id', $id)
            ->where(fn (Builder $query) => $query->where('status', 'pending')
                ->orWhere(fn (Builder $query) => $query->where('status', 'delivering')->where('claimed_at', '<', $stale)))
            ->update(['status' => 'delivering', 'claimed_at' => self::time($now), 'updated_at' => self::time($now)]);
        if ($claimed !== 1) {
            return null;
        }
        $row = self::table(self::OUTBOX)->where('id', $id)->first();

        return $row === null ? null : OutboxEntry::fromRow($row);
    }

    /** Record the outcome of a delivery. */
    public static function finishOutbox(int $id, ?string $error, int $maxAttempts): void
    {
        $now = self::now();
        $attempts = (int) (self::table(self::OUTBOX)->where('id', $id)->value('attempts') ?? 0) + 1;
        $values = $error === null
            ? ['status' => 'delivered', 'delivered_at' => $now, 'last_error' => null]
            : ['status' => $attempts >= $maxAttempts ? 'failed' : 'pending', 'last_error' => $error];
        self::table(self::OUTBOX)->where('id', $id)->update($values + ['attempts' => $attempts, 'updated_at' => $now]);
    }

    /** @return list<OutboxEntry> undelivered rows of an owner (null: every owner) last touched before `$before` */
    public static function pendingOutbox(?string $tenantId, Carbon $before, int $limit): array
    {
        $query = self::table(self::OUTBOX)->whereIn('status', ['pending', 'delivering'])->where('updated_at', '<', self::time($before));
        if ($tenantId !== null) {
            $query->where('tenant_id', $tenantId);
        }

        return array_values($query->orderBy('id')->limit($limit)->get()->map(fn ($row) => OutboxEntry::fromRow($row))->all());
    }

    /** @return list<OutboxEntry> oldest first */
    public static function outboxFor(int $paymentId): array
    {
        return array_values(self::table(self::OUTBOX)->where('payment_transaction_id', $paymentId)->orderBy('id')->get()
            ->map(fn ($row) => OutboxEntry::fromRow($row))->all());
    }

    // -----------------------------------------------------------------------------------------
    // Mirrors

    public static function findMirror(string $tenantId, string $reference): ?PaymentTransaction
    {
        return self::first(self::table(self::TRANSACTIONS)->where('tenant_id', $tenantId)->where('reference', $reference)->where('collector', 'central'));
    }

    /** Insert the mirror of `$central` for tenant `$tenantId` (pending; the sync applies the status). */
    public static function insertMirror(string $tenantId, PaymentTransaction $central): void
    {
        $now = self::now();
        self::table(self::TRANSACTIONS)->insertOrIgnore([
            'tenant_id' => $tenantId,
            'provider' => $central->provider,
            'driver' => $central->driver,
            'reference' => $central->reference,
            'provider_reference' => $central->providerReference,
            'transaction_id' => $central->transactionId,
            'amount_minor' => $central->amount->minor,
            'refunded_minor' => 0,
            'currency' => $central->amount->currency->code,
            'status' => PaymentStatus::Pending->value,
            'method' => $central->method === null ? null : Json::encode($central->method->toArray()),
            'description' => $central->description,
            'action' => $central->action === null ? null : Json::encode($central->action->toArray()),
            'customer' => self::json($central->customer),
            'metadata' => Json::encode(Json::map($central->metadata)),
            'collector' => 'central',
            'beneficiary_id' => '',
            'mirror_of' => $central->reference,
            'needs_review' => false,
            'created_at' => $now,
            'updated_at' => $now,
        ]);
    }
}
