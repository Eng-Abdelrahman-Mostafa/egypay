<?php

declare(strict_types=1);

namespace Egypay\Store;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Support\Json;
use Illuminate\Database\Query\Builder;

/** The queries on `payment_intents` and `payment_fx_quotes`, on the current default connection. */
final class Intents
{
    public const QUOTES = 'payment_fx_quotes';

    /**
     * Insert an open intent; null when the reference or idempotency key is taken.
     *
     * @param  array<string, mixed>  $customer
     * @param  array<string, mixed>  $metadata
     * @param  array<string, mixed>  $template
     */
    public static function insert(
        string $tenantId,
        string $reference,
        ?string $idempotencyKey,
        string $fingerprint,
        Money $amount,
        ?string $description,
        array $customer,
        mixed $items,
        array $metadata,
        array $template,
        string $beneficiaryId,
    ): ?PaymentIntent {
        $now = Store::now();
        $inserted = Store::table(Store::INTENTS)->insertOrIgnore([
            'tenant_id' => $tenantId,
            'reference' => $reference,
            'idempotency_key' => $idempotencyKey,
            'fingerprint' => $fingerprint,
            'amount_minor' => $amount->minor,
            'currency' => $amount->currency->code,
            'status' => 'open',
            'description' => $description,
            'customer' => Json::encode(Json::map($customer)),
            'items' => Json::encode($items),
            'metadata' => Json::encode(Json::map($metadata)),
            'options' => Json::encode(Json::map($template)),
            'beneficiary_id' => $beneficiaryId,
            'created_at' => $now,
            'updated_at' => $now,
        ]);

        return $inserted === 0 ? null : self::find($tenantId, $reference);
    }

    private static function first(Builder $query): ?PaymentIntent
    {
        $row = $query->first();

        return $row === null ? null : PaymentIntent::fromRow($row);
    }

    /** An intent by reference within an owner. */
    public static function find(string $tenantId, string $reference): ?PaymentIntent
    {
        return self::first(Store::table(Store::INTENTS)->where('tenant_id', $tenantId)->where('reference', $reference));
    }

    public static function findId(int $id): ?PaymentIntent
    {
        return self::first(Store::table(Store::INTENTS)->where('id', $id));
    }

    /** An intent by idempotency key within an owner. */
    public static function findByKey(string $tenantId, string $key): ?PaymentIntent
    {
        return self::first(Store::table(Store::INTENTS)->where('tenant_id', $tenantId)->where('idempotency_key', $key));
    }

    /** An intent by id, locked until the surrounding transaction ends. */
    public static function lock(int $id): PaymentIntent
    {
        return self::first(Store::table(Store::INTENTS)->where('id', $id)->lockForUpdate())
            ?? throw EgypayException::notFound("payment intent #{$id}");
    }

    /**
     * Record `$transactionId` as the attempt that paid intent `$id`, unless another attempt
     * already did (a conditional update, so concurrent attempts can't both win). Whether this one won.
     */
    public static function claimPaid(int $id, int $transactionId): bool
    {
        $now = Store::now();

        return Store::table(Store::INTENTS)->where('id', $id)->whereNull('paid_transaction_id')->update([
            'status' => 'paid',
            'paid_transaction_id' => $transactionId,
            'paid_at' => $now,
            'updated_at' => $now,
        ]) > 0;
    }

    /** @param  array<string, mixed>  $values */
    public static function update(int $id, array $values): int
    {
        return Store::table(Store::INTENTS)->where('id', $id)->update($values + ['updated_at' => Store::now()]);
    }

    /**
     * The attempts of an intent, oldest first.
     *
     * @return list<PaymentTransaction>
     */
    public static function attempts(int $intentId): array
    {
        $rows = Store::table(Store::TRANSACTIONS)->where('intent_id', $intentId)->orderBy('id')->get();

        return array_values(array_map(fn ($row) => PaymentTransaction::fromRow($row), $rows->all()));
    }
}
