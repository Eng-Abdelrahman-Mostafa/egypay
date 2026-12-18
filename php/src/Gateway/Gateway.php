<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Money\Money;

/**
 * The interface every payment provider implements (R1). Drivers are stateless: the config is
 * passed to every call. Operations a provider has no API for throw `unsupported`.
 */
interface Gateway
{
    /** The driver's name (`paymob`). */
    public function name(): string;

    public function configKeys(): ConfigKeys;

    public function capabilities(): Capabilities;

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout;

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry;

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult;

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult;

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult;

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult;

    /** Charge a saved card by its token. */
    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout;

    /** Charge a saved card (drivers that need more than the token override this). */
    public function chargeSaved(DriverConfig $config, CheckoutRequest $request, CardToken $card): Checkout;

    /** Complete a payer-approved payment (PayPal: capture the order) (R71). */
    public function complete(DriverConfig $config, PaymentRef $payment): Inquiry;

    /** @return list<ProviderMethod> the methods the provider lists for an amount (R67) */
    public function providerMethods(DriverConfig $config, Money $amount): array;

    /** Verify the signature over the exact bytes, then parse (fails closed, R21). */
    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent;

    /** Verify a webhook that needs keys fetched from elsewhere (PayPal); defaults to parseWebhook. */
    public function verifyWebhook(DriverConfig $config, IncomingRequest $request, KeyStore $keys): WebhookEvent;

    /** Whether a request on the single callback URL looks like this provider's, by shape only. */
    public function claimsWebhook(IncomingRequest $request): bool;

    /** Seconds a signed timestamp may be off (0: the provider signs none). */
    public function webhookTolerance(): int;

    /** Verify a browser return (never settles: the payment is inquired). */
    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome;

    public function webhookAck(): WebhookAck;
}
