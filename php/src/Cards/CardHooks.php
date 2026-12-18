<?php

declare(strict_types=1);

namespace Egypay\Cards;

use Egypay\Gateway\CardToken;
use Egypay\Store\PaymentTransaction;

/**
 * Where the payments layer keeps saved cards and provider customers. Bind an implementation in
 * the container to enable saved cards; without one, checkouts and settlements skip them.
 */
interface CardHooks
{
    /** The provider's customer id kept for `$customerId` of an owner and gateway, if any. */
    public function providerCustomer(string $tenantId, string $gateway, string $customerId): ?string;

    /** Keep the card a paid payment reported (once per token). */
    public function remember(PaymentTransaction $payment, CardToken $card): void;

    /** Whether the card of this payment is already kept. */
    public function savedBy(PaymentTransaction $payment): bool;
}
