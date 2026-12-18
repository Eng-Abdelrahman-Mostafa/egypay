<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Operation;

/** Defaults for the optional operations: `unsupported`, no listed methods, the generic return. */
abstract class AbstractGateway implements Gateway
{
    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        throw EgypayException::unsupported($this->name(), Operation::Refund);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        throw EgypayException::unsupported($this->name(), Operation::Void);
    }

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult
    {
        throw EgypayException::unsupported($this->name(), Operation::Capture);
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        throw EgypayException::unsupported($this->name(), Operation::Cancel);
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        throw EgypayException::unsupported($this->name(), Operation::ChargeSavedCard);
    }

    public function chargeSaved(DriverConfig $config, CheckoutRequest $request, CardToken $card): Checkout
    {
        return $this->chargeSavedCard($config, $request, $card->token);
    }

    public function complete(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        throw EgypayException::unsupported($this->name(), Operation::Complete);
    }

    public function providerMethods(DriverConfig $config, Money $amount): array
    {
        return [];
    }

    public function verifyWebhook(DriverConfig $config, IncomingRequest $request, KeyStore $keys): WebhookEvent
    {
        return $this->parseWebhook($config, $request);
    }

    public function claimsWebhook(IncomingRequest $request): bool
    {
        return true;
    }

    public function webhookTolerance(): int
    {
        return 0;
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        $fields = $request->fields();
        $reference = null;
        foreach (['reference', 'merchantOrderId', 'merchantRefNumber', 'merchant_order_id'] as $key) {
            if (array_key_exists($key, $fields)) {
                $reference = $fields[$key];
                break;
            }
        }

        return new ReturnOutcome($reference === '' ? null : $reference, null, false);
    }

    public function webhookAck(): WebhookAck
    {
        return new WebhookAck;
    }
}
