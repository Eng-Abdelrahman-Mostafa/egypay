<?php

declare(strict_types=1);

namespace Egypay;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Circuit\CircuitBreaker;
use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\Gateway;
use Egypay\Gateway\HttpKeyStore;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\KeyStore;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\ReturnOutcome;
use Egypay\Gateway\WebhookAck;
use Egypay\Gateway\WebhookEvent;
use Egypay\Money\Money;
use Egypay\Store\Store;
use Illuminate\Support\Facades\Log;

/**
 * A driver bound to the credentials resolved for it. Its provider calls refuse to run inside an
 * egypay database transaction: a slow provider would hold row locks.
 */
final class Driver
{
    public function __construct(
        private readonly Gateway $gateway,
        private DriverConfig $config,
        private readonly string $owner,
        private readonly KeyStore $keys,
        private readonly ?CircuitBreaker $circuits = null,
    ) {}

    /** Whether the circuit breaker lets this gateway be called now. */
    public function circuitClosed(): bool
    {
        return $this->circuits === null || $this->circuits->isClosed($this->owner, $this->config->name);
    }

    /**
     * Run a provider call, feeding the circuit breaker.
     *
     * @template T
     *
     * @param  callable(): T  $call
     * @return T
     */
    private function recorded(callable $call): mixed
    {
        try {
            $result = $call();
        } catch (\Throwable $error) {
            $this->circuits?->record($this->owner, $this->config->name, $error);
            throw $error;
        }
        $this->circuits?->record($this->owner, $this->config->name);

        return $result;
    }

    private function closedOrFail(): void
    {
        if (! $this->circuitClosed()) {
            throw EgypayException::circuitOpen($this->config->name);
        }
    }

    /** The gateway config name. */
    public function name(): string
    {
        return $this->config->name;
    }

    public function config(): DriverConfig
    {
        return $this->config;
    }

    public function setConfig(DriverConfig $config): void
    {
        $this->config = $config;
    }

    public function gateway(): Gateway
    {
        return $this->gateway;
    }

    /** The owner key whose credentials this driver holds (`''` for central). */
    public function owner(): string
    {
        return $this->owner;
    }

    public function capabilities(): Capabilities
    {
        return $this->gateway->capabilities();
    }

    private function outsideTransaction(): void
    {
        if (Store::inTransaction()) {
            throw EgypayException::framework("egypay refused to call provider `{$this->config->name}` inside a database transaction");
        }
    }

    /** Start a payment (the request is validated first). */
    public function checkout(CheckoutRequest $request): Checkout
    {
        $request->validate();
        $this->outsideTransaction();
        $this->closedOrFail();
        $checkout = $this->recorded(fn () => $this->gateway->checkout($this->config, $request));
        Log::info('egypay checkout started', ['provider' => $this->config->name, 'reference' => $checkout->reference, 'status' => $checkout->status->value]);

        return $checkout;
    }

    public function chargeSavedCard(CheckoutRequest $request, string $token): Checkout
    {
        $request->validate();
        $this->outsideTransaction();

        $this->closedOrFail();

        return $this->recorded(fn () => $this->gateway->chargeSavedCard($this->config, $request, $token));
    }

    public function chargeSaved(CheckoutRequest $request, CardToken $card): Checkout
    {
        $request->validate();
        $this->outsideTransaction();

        $this->closedOrFail();

        return $this->recorded(fn () => $this->gateway->chargeSaved($this->config, $request, $card));
    }

    public function complete(PaymentRef $payment): Inquiry
    {
        $this->outsideTransaction();

        return $this->gateway->complete($this->config, $payment);
    }

    public function inquire(PaymentRef $payment): Inquiry
    {
        $this->outsideTransaction();

        return $this->recorded(fn () => $this->gateway->inquire($this->config, $payment));
    }

    public function refund(PaymentRef $payment, RefundRequest $request): OperationResult
    {
        if ($request->amount->minor <= 0 || ! $request->amount->currency->equals($payment->amount->currency)) {
            throw EgypayException::invalidRequest("cannot refund {$request->amount} of a {$payment->amount} payment");
        }
        $this->outsideTransaction();

        return $this->gateway->refund($this->config, $payment, $request);
    }

    public function void(PaymentRef $payment): OperationResult
    {
        $this->outsideTransaction();

        return $this->gateway->void($this->config, $payment);
    }

    public function capture(PaymentRef $payment, Money $amount): OperationResult
    {
        $this->outsideTransaction();

        return $this->gateway->capture($this->config, $payment, $amount);
    }

    public function cancel(PaymentRef $payment): OperationResult
    {
        $this->outsideTransaction();

        return $this->gateway->cancel($this->config, $payment);
    }

    /** Verify and parse a webhook (signature over the raw bytes first). */
    public function parseWebhook(IncomingRequest $request): WebhookEvent
    {
        return $this->gateway->parseWebhook($this->config, $request);
    }

    /** Verify a webhook, fetching keys when the driver needs them. */
    public function verifyWebhook(IncomingRequest $request): WebhookEvent
    {
        $keys = $this->keys;
        $hosts = $this->config->get('cert_hosts');
        if ($keys instanceof HttpKeyStore && $hosts !== null) {
            // The gateway allows other certificate hosts: the store's fence follows it.
            $keys = new HttpKeyStore(array_values(array_filter(array_map('trim', explode(',', $hosts)), fn (string $host) => $host !== '')), $this->config->name);
        }

        return $this->gateway->verifyWebhook($this->config, $request, $keys);
    }

    /** Whether the request looks like this driver's (a pre-filter only). */
    public function claimsWebhook(IncomingRequest $request): bool
    {
        return $this->gateway->claimsWebhook($request);
    }

    /**
     * The maximum age of a signed webhook timestamp: the gateway's `webhook_tolerance` option,
     * else `$global` when non-zero, else the driver's default. 0 means unchecked.
     */
    public function webhookTolerance(int $global): int
    {
        $option = $this->config->get('webhook_tolerance');
        if ($option !== null && preg_match('/^\d+$/', $option)) {
            return (int) $option;
        }

        return $global > 0 ? $global : $this->gateway->webhookTolerance();
    }

    public function verifyReturn(IncomingRequest $request): ReturnOutcome
    {
        return $this->gateway->verifyReturn($this->config, $request);
    }

    public function webhookAck(): WebhookAck
    {
        return $this->gateway->webhookAck();
    }
}
