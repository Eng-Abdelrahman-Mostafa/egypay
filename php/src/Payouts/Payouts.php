<?php

declare(strict_types=1);

namespace Egypay\Payouts;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Exceptions\EgypayException;
use Egypay\Payments;
use Egypay\Store\Store;
use Egypay\Tenancy\Owner;
use Throwable;

/**
 * Stored, idempotent payouts for a scope. Every payout is stored (`payment_payouts`) under its
 * idempotency key before the provider is called, so a retried request never pays twice; the
 * destination is kept encrypted with the application key.
 */
final class Payouts
{
    public const TABLE = 'payment_payouts';

    public function __construct(private readonly Payments $payments) {}

    /** A payout by egypay reference. */
    public function find(string $reference): ?Payout
    {
        $owner = $this->payments->owner();
        $row = $this->payments->inStorage($owner, fn () => Store::table(self::TABLE)
            ->where('tenant_id', $owner->key)->where('reference', $reference)->first());

        return $row === null ? null : Payout::fromRow($row);
    }

    private function findByKey(Owner $owner, string $key): ?Payout
    {
        $row = $this->payments->inStorage($owner, fn () => Store::table(self::TABLE)
            ->where('tenant_id', $owner->key)->where('idempotency_key', $key)->first());

        return $row === null ? null : Payout::fromRow($row);
    }

    /**
     * Send a payout through `$provider`. The same idempotency key returns the first payout
     * without calling the provider again (a different amount, currency or destination is
     * `idempotency_conflict`). A provider error that leaves the outcome unknown keeps the payout
     * `pending` for {@see sync()}; a clear refusal marks it `failed`.
     */
    public function send(string $provider, PayoutRequest $request): Payout
    {
        if ($request->amount->minor <= 0) {
            throw EgypayException::invalidRequest('a payout must be positive');
        }
        if ($request->idempotencyKey === '' || $request->destination === '') {
            throw EgypayException::invalidRequest('a payout needs a destination and an idempotency key');
        }
        $owner = $this->payments->owner();
        $egypay = $this->payments->egypay();
        $config = $egypay->driverFor($owner, $provider)->config();
        $gateway = $egypay->payoutGateway($config->driver);
        $crypt = LaravelCrypt::fromApp();

        $existing = $this->findByKey($owner, $request->idempotencyKey);
        if ($existing !== null) {
            return $this->sameOrConflict($crypt, $existing, $request);
        }

        self::outsideTransaction($provider);
        $reference = 'po_'.substr(CheckoutRequest::newReference(), 4);
        try {
            $destination = $crypt->encryptString($request->destination);
        } catch (Throwable $error) {
            throw EgypayException::config("cannot encrypt a payout destination: {$error->getMessage()}");
        }
        $now = Store::now();
        $values = [
            'tenant_id' => $owner->key,
            'provider' => $provider,
            'reference' => $reference,
            'idempotency_key' => $request->idempotencyKey,
            'amount_minor' => $request->amount->minor,
            'currency' => $request->amount->currency->code,
            'method' => $request->method,
            'destination' => $destination,
            'destination_hint' => PayoutRequest::hint($request->destination),
            'status' => PayoutStatus::Pending->value,
            'created_at' => $now,
            'updated_at' => $now,
        ];
        $inserted = $this->payments->inStorage($owner, fn (): int => Store::table(self::TABLE)->insertOrIgnore($values));
        if ($inserted === 0) {
            // Lost a race on the idempotency key.
            $winner = $this->findByKey($owner, $request->idempotencyKey)
                ?? throw EgypayException::idempotencyConflict($request->idempotencyKey);

            return $this->sameOrConflict($crypt, $winner, $request);
        }

        try {
            $result = $gateway->send($config, $reference, $request);
        } catch (Throwable $error) {
            $error = EgypayException::from($error);
            $values = $error->isAmbiguous()
                ? ['last_error' => $error->getMessage()]
                : ['status' => PayoutStatus::Failed->value, 'last_error' => $error->getMessage()];
            $this->update($owner, $reference, $values, false);
            throw $error;
        }
        $this->update($owner, $reference, [
            'status' => $result->status->value,
            'provider_reference' => $result->providerReference,
            'raw' => Store::json($result->raw),
        ], $result->status !== PayoutStatus::Pending);

        return $this->find($reference) ?? throw EgypayException::notFound("payout `{$reference}`");
    }

    /**
     * Ask the provider for a pending payout's state and record it (a finished payout never changes
     * again).
     */
    public function sync(string $reference): Payout
    {
        $payout = $this->find($reference) ?? throw EgypayException::notFound("payout `{$reference}`");
        if ($payout->payoutStatus() !== PayoutStatus::Pending) {
            return $payout;
        }
        $owner = $this->payments->owner();
        $egypay = $this->payments->egypay();
        $config = $egypay->driverFor($owner, $payout->provider)->config();
        self::outsideTransaction($payout->provider);
        $result = $egypay->payoutGateway($config->driver)->status($config, $payout->reference, $payout->providerReference);
        $this->update($owner, $reference, [
            'status' => $result->status->value,
            'raw' => Store::json($result->raw),
        ], $result->status !== PayoutStatus::Pending);

        return $this->find($reference) ?? throw EgypayException::notFound("payout `{$reference}`");
    }

    /**
     * Refuse a payout provider call inside one of egypay's database transactions (a slow provider
     * would hold its row locks), as every payment provider call is.
     */
    private static function outsideTransaction(string $provider): void
    {
        if (Store::inTransaction()) {
            throw EgypayException::framework("egypay refused to call payout provider `{$provider}` inside a database transaction");
        }
    }

    /** The stored payout of a repeated key, or `idempotency_conflict` when the request differs. */
    private function sameOrConflict(LaravelCrypt $crypt, Payout $existing, PayoutRequest $request): Payout
    {
        try {
            $sameDestination = $crypt->decryptString($existing->destination) === $request->destination;
        } catch (Throwable) {
            $sameDestination = false;
        }
        if ($existing->amountMinor !== $request->amount->minor
            || $existing->currency !== $request->amount->currency->code
            || ! $sameDestination) {
            throw EgypayException::idempotencyConflict($request->idempotencyKey);
        }

        return $existing;
    }

    /**
     * Record what the provider said; only a payout still pending changes.
     *
     * @param  array<string, mixed>  $values
     */
    private function update(Owner $owner, string $reference, array $values, bool $finished): void
    {
        $now = Store::now();
        if ($finished) {
            $values['completed_at'] = $now;
        }
        $values['updated_at'] = $now;
        $this->payments->inStorage($owner, fn () => Store::table(self::TABLE)
            ->where('tenant_id', $owner->key)
            ->where('reference', $reference)
            ->where('status', PayoutStatus::Pending->value)
            ->update($values));
    }
}
