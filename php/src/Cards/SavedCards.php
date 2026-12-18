<?php

declare(strict_types=1);

namespace Egypay\Cards;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Payments;
use Egypay\Payments\StartedPayment;
use Egypay\Store\Store;
use Throwable;

/**
 * The cards saved in a scope: list them, forget one, and charge one on the gateway that saved it,
 * stored like any checkout (same checks and events).
 */
final class SavedCards
{
    public function __construct(private readonly Payments $payments) {}

    /** @return list<SavedCard> the active cards saved for `$customer`, newest first */
    public function for(string $customer): array
    {
        $owner = $this->payments->owner();

        $rows = $this->payments->inStorage($owner, fn (): array => Store::table(DatabaseCardHooks::CARDS)
            ->where('tenant_id', $owner->key)
            ->where('customer', $customer)
            ->where('status', 'active')
            ->orderByDesc('id')
            ->get()
            ->all());

        return array_values(array_map(fn (object $row) => SavedCard::fromRow($row), $rows));
    }

    /** An active card of this scope, or `not_found`. */
    public function find(int $id): SavedCard
    {
        $owner = $this->payments->owner();
        $row = $this->payments->inStorage($owner, fn () => Store::table(DatabaseCardHooks::CARDS)
            ->where('tenant_id', $owner->key)
            ->where('id', $id)
            ->where('status', 'active')
            ->first());

        return $row === null ? throw EgypayException::notFound("saved card #{$id}") : SavedCard::fromRow($row);
    }

    /** Forget a saved card: it is marked deleted and its token erased. */
    public function delete(int $id): void
    {
        $card = $this->find($id);
        $this->payments->inStorage($this->payments->owner(), fn () => Store::table(DatabaseCardHooks::CARDS)
            ->where('id', $card->id)
            ->update(['status' => 'deleted', 'token' => null, 'updated_at' => Store::now()]));
    }

    /**
     * Charge saved card `$id`; the request's customer id must be the card's customer
     * (`invalid_request` otherwise). Runs on the gateway that saved the card.
     */
    public function charge(int $id, CheckoutRequest $request): StartedPayment
    {
        $card = $this->find($id);
        if ($request->customer->id !== $card->customer) {
            throw EgypayException::invalidRequest('the card belongs to another customer');
        }
        try {
            $token = LaravelCrypt::fromApp()->decryptString($card->token ?? '');
        } catch (Throwable $error) {
            throw EgypayException::config("cannot decrypt a card token: {$error->getMessage()}");
        }
        $instrument = new CardToken($token, $card->lastFour, $card->brand, providerCustomer: $card->providerCustomer, kind: $card->kind);

        return $this->payments->start($this->payments->owner(), $card->provider, $request, null, $instrument);
    }
}
