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
use Egypay\Http\HttpResponse;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Support\Json;

/**
 * Paymob legacy Accept API: auth token → order → payment key, then a card iframe, a wallet
 * redirect or a kiosk bill reference. Credentials: `api_key`, `hmac_secret`; options:
 * `integration_ids`, `iframe_id`, `base_url`.
 */
final class PaymobLegacy extends AbstractGateway
{
    public function name(): string
    {
        return 'paymob_legacy';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['api_key', 'hmac_secret'],
            ['integration_ids', 'iframe_id', 'base_url'],
            ['api_key', 'hmac_secret', 'integration_ids'],
        );
    }

    public function capabilities(): Capabilities
    {
        return Accept::capabilities(true);
    }

    /** Register the order, issue a payment key and start the method's flow. */
    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $http = new HttpClient($config);
        $method = $request->primaryMethod() ?? PaymentMethod::card();
        $integration = Accept::integrationIds($config, [$method])[0]
            ?? throw EgypayException::notConfigured($config->name, 'integration_ids');
        $token = Accept::authToken($http, $config);
        $bearer = ['Authorization' => "Bearer {$token}"];
        $base = Accept::base($config);

        $orderBody = [
            'auth_token' => $token,
            'delivery_needed' => false,
            'amount_cents' => $request->amount->minor,
            'currency' => $request->amount->currency->code,
            'merchant_order_id' => $request->reference,
            'items' => Accept::items($request->itemsOrTotal(), true),
        ];
        $order = $http->ensure($http->postJson($base.'/api/ecommerce/orders', $bearer, $orderBody), Accept::errorFields(...));
        $orderId = Json::text($order->body, '/id') ?? throw EgypayException::decode($config->name, 'the order has no id');

        $keyBody = [
            'auth_token' => $token,
            'amount_cents' => $request->amount->minor,
            'expiration' => $request->expiresIn ?? 3600,
            'order_id' => $orderId,
            'billing_data' => Accept::billingData($request),
            'currency' => $request->amount->currency->code,
            'integration_id' => $integration,
            'lock_order_when_paid' => true,
        ];
        $key = $http->ensure($http->postJson($base.'/api/acceptance/payment_keys', $bearer, $keyBody), Accept::errorFields(...));
        $paymentToken = Json::text($key->body, '/token')
            ?? throw EgypayException::decode($config->name, 'the payment key response has no token');

        switch ($method->type) {
            case 'wallet':
                $phone = $request->optionString('wallet_phone') ?? $request->customer->phone;
                if (trim($phone) === '') {
                    throw EgypayException::invalidRequest("a wallet payment needs the customer's phone (or the `wallet_phone` option)");
                }
                $pay = $this->pay($http, $config, ['identifier' => $phone, 'subtype' => 'WALLET'], $paymentToken);
                $url = Json::firstText($pay->body, ['/redirect_url', '/iframe_redirection_url'])
                    ?? throw EgypayException::decode($config->name, 'the wallet response has no redirect_url');
                $action = CheckoutAction::redirect($url);
                $status = PaymentStatus::RequiresAction;
                $last = $pay->body;
                break;
            case 'kiosk':
            case 'fawry_reference':
                $pay = $this->pay($http, $config, ['identifier' => 'AGGREGATOR', 'subtype' => 'AGGREGATOR'], $paymentToken);
                $code = Json::firstText($pay->body, ['/data/bill_reference', '/bill_reference'])
                    ?? throw EgypayException::decode($config->name, 'the kiosk response has no bill_reference');
                $action = CheckoutAction::referenceCode($code, 'kiosk');
                $status = PaymentStatus::Pending;
                $last = $pay->body;
                break;
            default:
                $iframe = $config->require('iframe_id');
                $action = CheckoutAction::iframe("{$base}/api/acceptance/iframes/{$iframe}?payment_token={$paymentToken}");
                $status = PaymentStatus::Pending;
                $last = $key->body;
        }

        return new Checkout(
            $config->name,
            $request->reference,
            $orderId,
            $status,
            $action,
            $request->amount,
            $http->redact(['order' => $orderBody, 'payment_key' => $keyBody]),
            $http->redact(['order' => $order->body, 'payment' => $last]),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        return Accept::inquire($config, $payment);
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        return Accept::refund($config, $payment, $request, true);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        return Accept::void($config, $payment, true);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        return Accept::parseWebhook($config, $request);
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        return Accept::verifyReturn($config, $request);
    }

    /** @param  array<string, string>  $source */
    private function pay(HttpClient $http, DriverConfig $config, array $source, string $paymentToken): HttpResponse
    {
        return $http->ensure(
            $http->postJson(Accept::base($config).'/api/acceptance/payments/pay', [], ['source' => $source, 'payment_token' => $paymentToken]),
            Accept::errorFields(...),
        );
    }
}
