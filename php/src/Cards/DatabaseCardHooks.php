<?php

declare(strict_types=1);

namespace Egypay\Cards;

use Egypay\Crypt\LaravelCrypt;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Store;
use Throwable;

/**
 * Saved cards in `payment_saved_cards` (token encrypted with the application key, one row per
 * token and per payment) and provider customers in `payment_provider_customers`. Runs on the
 * storage connection the caller is in, inside the settlement transaction.
 */
final class DatabaseCardHooks implements CardHooks
{
    public const CARDS = 'payment_saved_cards';

    public const PROVIDER_CUSTOMERS = 'payment_provider_customers';

    /** The customer id a payment was made for, if any. */
    public static function customerId(PaymentTransaction $payment): ?string
    {
        $id = $payment->customer['id'] ?? null;

        return is_string($id) && $id !== '' ? $id : null;
    }

    public function providerCustomer(string $tenantId, string $gateway, string $customerId): ?string
    {
        $value = Store::table(self::PROVIDER_CUSTOMERS)
            ->where('tenant_id', $tenantId)
            ->where('provider', $gateway)
            ->where('customer', $customerId)
            ->value('provider_customer_id');

        return $value === null ? null : (string) $value;
    }

    /**
     * Keep the card a paid payment reported. Only payments that asked to save the card and name a
     * customer keep it; the same token is stored once.
     */
    public function remember(PaymentTransaction $payment, CardToken $card): void
    {
        $asked = ($payment->metadata['egypay_save_card'] ?? false) === true;
        $customer = self::customerId($payment);
        if (! $asked || $customer === null || $card->token === '') {
            return;
        }
        $hash = hash('sha256', $card->token);
        $known = Store::table(self::CARDS)
            ->where('tenant_id', $payment->tenantId)
            ->where('provider', $payment->provider)
            ->where('token_hash', $hash)
            ->exists();
        if ($known) {
            return;
        }
        try {
            $token = LaravelCrypt::fromApp()->encryptString($card->token);
        } catch (Throwable $error) {
            throw EgypayException::config("cannot encrypt a card token: {$error->getMessage()}");
        }
        $now = Store::now();
        Store::table(self::CARDS)->insertOrIgnore([
            'tenant_id' => $payment->tenantId,
            'provider' => $payment->provider,
            'customer' => $customer,
            'reference' => $payment->reference,
            'status' => 'active',
            'token' => $token,
            'token_hash' => $hash,
            'last_four' => $card->lastFour,
            'brand' => $card->brand,
            'expiry_month' => $card->expiryMonth,
            'expiry_year' => $card->expiryYear,
            'is_default' => false,
            'provider_customer' => $card->providerCustomer,
            'kind' => $card->kind,
            'created_at' => $now,
            'updated_at' => $now,
        ]);
        if ($card->providerCustomer !== null) {
            self::rememberProviderCustomer($payment, $card->providerCustomer);
        }
    }

    /** Keep the provider's customer id for one of your customers (the first one wins). */
    public static function rememberProviderCustomer(PaymentTransaction $payment, string $providerCustomer): void
    {
        $customer = self::customerId($payment);
        if ($customer === null) {
            return;
        }
        $now = Store::now();
        Store::table(self::PROVIDER_CUSTOMERS)->insertOrIgnore([
            'tenant_id' => $payment->tenantId,
            'provider' => $payment->provider,
            'customer' => $customer,
            'provider_customer_id' => $providerCustomer,
            'created_at' => $now,
            'updated_at' => $now,
        ]);
    }

    public function savedBy(PaymentTransaction $payment): bool
    {
        return Store::table(self::CARDS)
            ->where('tenant_id', $payment->tenantId)
            ->where('provider', $payment->provider)
            ->where('reference', $payment->reference)
            ->exists();
    }
}
