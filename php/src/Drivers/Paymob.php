<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Drivers\Paymob\Accept;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\AbstractGateway;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\ConfigKeys;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\ReturnOutcome;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\PaymentStatus;
use Egypay\Signature\Signature;
use Egypay\Support\Json;

/**
 * Paymob Intention API (unified checkout). Credentials: `secret_key`, `api_key`, `hmac_secret`;
 * options: `public_key`, `integration_ids` (`card=…,wallet=…,kiosk=…,valu=…`), `base_url`,
 * `checkout_url`.
 */
final class Paymob extends AbstractGateway
{
    public function name(): string
    {
        return 'paymob';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secret_key', 'api_key', 'hmac_secret'],
            ['public_key', 'integration_ids', 'base_url', 'checkout_url'],
            ['secret_key', 'public_key', 'hmac_secret', 'integration_ids'],
        );
    }

    public function capabilities(): Capabilities
    {
        return Accept::capabilities(false);
    }

    /** Create an intention and return the unified checkout session. */
    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $publicKey = $config->require('public_key');
        $headers = Accept::tokenHeader($config);
        $methods = Accept::integrationIds($config, $request->methods);
        $extras = ['reference' => $request->reference];
        foreach ($request->metadata as $key => $value) {
            $extras[$key] = $value;
        }
        $body = [
            'amount' => $request->amount->minor,
            'currency' => $request->amount->currency->code,
            'payment_methods' => $methods,
            'items' => Accept::items($request->itemsOrTotal(), false),
            'billing_data' => Accept::billingData($request),
            'special_reference' => $request->reference,
            'extras' => $extras,
        ];
        if ($request->webhookUrl !== null) {
            $body['notification_url'] = $request->webhookUrl;
        }
        if ($request->returnUrl !== null) {
            $body['redirection_url'] = $request->returnUrl;
        }
        if ($request->expiresIn !== null) {
            $body['expiration'] = $request->expiresIn;
        }
        $http = new HttpClient($config);
        $response = $http->ensure(
            $http->postJson(Accept::base($config).'/v1/intention/', $headers, $body),
            Accept::errorFields(...),
        );
        $clientSecret = Json::text($response->body, '/client_secret')
            ?? throw EgypayException::decode($config->name, 'the intention has no client_secret');
        $checkoutBase = $config->get('checkout_url') ?? Accept::base($config).'/unifiedcheckout/';
        $url = $checkoutBase.'?publicKey='.Signature::rfc3986($publicKey).'&clientSecret='.Signature::rfc3986($clientSecret);

        return new Checkout(
            $config->name,
            $request->reference,
            Json::firstText($response->body, ['/intention_order_id', '/id']),
            PaymentStatus::Pending,
            CheckoutAction::hostedSession($clientSecret, $url, null, $publicKey),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        return Accept::inquire($config, $payment);
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        return Accept::refund($config, $payment, $request, false);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        return Accept::void($config, $payment, false);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        return Accept::parseWebhook($config, $request);
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        return Accept::verifyReturn($config, $request);
    }
}
