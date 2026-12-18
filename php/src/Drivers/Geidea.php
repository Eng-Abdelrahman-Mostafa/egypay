<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\AbstractGateway;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\ConfigKeys;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\Http\HttpResponse;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Operation;
use Egypay\OperationStatus;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Egypay\WebhookKind;
use Illuminate\Support\Carbon;
use Throwable;

/**
 * Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
 * signed callbacks.
 *
 * Credentials: `api_password`. Options: `public_key`, `base_url` (KSA and UAE have their own
 * hosts), `checkout_url`, `script_url`, `refund_path`. Geidea has no separate sandbox host: the
 * session id is the checkout's provider reference, and the order id that arrives with the
 * callback becomes the transaction id (inquiries, refunds and voids need it).
 */
final class Geidea extends AbstractGateway
{
    private const API = 'https://api.merchant.geidea.net';

    public function name(): string
    {
        return 'geidea';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['api_password'],
            ['public_key', 'base_url', 'checkout_url', 'script_url', 'refund_path'],
            ['api_password', 'public_key'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void, Operation::Cancel, Operation::Webhook, Operation::Return],
            ['card', 'meeza', 'bnpl', 'bank_installments', 'apple_pay'],
            // `detailedStatus`, which tells paid from authorised or refunded, is not signed.
            signatureCoversOutcome: false,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /** The timestamp format Geidea's samples send (`2/21/2024 5:16:48 AM`, UTC). */
    public static function timestamp(): string
    {
        return Carbon::now()->utc()->format('n/j/Y g:i:s A');
    }

    /**
     * The session request's signature:
     * `base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))`.
     */
    public static function sessionSignature(string $apiPassword, string $publicKey, string $amount, string $currency, string $reference, string $timestamp): string
    {
        return Signature::hmacSha256Base64($apiPassword, $publicKey.$amount.$currency.$reference.$timestamp);
    }

    /**
     * The string a callback is signed over (without the key).
     *
     * @param  mixed  $order  the callback's `order` object
     */
    public static function callbackString(string $publicKey, mixed $order, string $timestamp): string
    {
        $field = fn (string $key) => is_array($order) && array_key_exists($key, $order) ? Json::valueText($order[$key]) : '';
        $amount = is_array($order) && array_key_exists('amount', $order) ? self::twoDp($order['amount']) : '';

        return $publicKey.$amount.$field('currency').$field('orderId').$field('status').$field('merchantReferenceId').$timestamp;
    }

    /**
     * Normalise an order's `status` / `detailedStatus`.
     *
     * @return array{0: PaymentStatus, 1: string} the status and the raw `status/detailedStatus`
     */
    public static function statusOf(mixed $order): array
    {
        $status = Json::text($order, '/status') ?? '';
        $detailed = Json::text($order, '/detailedStatus') ?? '';
        $raw = $detailed === '' ? $status : "{$status}/{$detailed}";
        $normalised = match (strtolower($detailed)) {
            'paid', 'captured' => strcasecmp($status, 'success') === 0 ? PaymentStatus::Paid : PaymentStatus::Pending,
            'authorized' => PaymentStatus::Authorized,
            'refunded' => PaymentStatus::Refunded,
            'partiallyrefunded', 'partially_refunded' => PaymentStatus::PartiallyRefunded,
            'voided', 'reversed' => PaymentStatus::Voided,
            'cancelled', 'canceled' => PaymentStatus::Cancelled,
            'expired' => PaymentStatus::Expired,
            'failed', 'declined', 'authenticationfailed' => PaymentStatus::Failed,
            default => strtolower($status) === 'failed' ? PaymentStatus::Failed : PaymentStatus::Pending,
        };

        return [$normalised, $raw];
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::basic($config);
        $publicKey = $config->require('public_key');
        $password = $config->secret('api_password');
        $amount = $request->amount->toDecimal();
        $currency = $request->amount->currency->code;
        $timestamp = self::timestamp();
        $signature = self::sessionSignature($password, $publicKey, $amount, $currency, $request->reference, $timestamp);
        $body = [
            'amount' => self::number($amount),
            'currency' => $currency,
            'timestamp' => $timestamp,
            'merchantReferenceId' => $request->reference,
            'signature' => $signature,
            'paymentOperation' => 'Pay',
            'language' => $request->language->value,
        ];
        if ($request->webhookUrl !== null) {
            $body['callbackUrl'] = $request->webhookUrl;
        }
        if ($request->returnUrl !== null) {
            $body['returnUrl'] = $request->returnUrl;
        }
        $customer = $request->customer;
        if ($customer->email !== '' || $customer->phone !== '') {
            $body['customer'] = ['email' => $customer->email, 'phoneNumber' => $customer->phone];
        }
        if ($request->metadata !== []) {
            $body['metadata'] = ['custom' => Json::encode(Json::map(self::sortedKeys($request->metadata)))];
        }
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(self::api($config).'/payment-intent/api/v2/direct/session', $headers, $body));
        $session = Json::text($response->body, '/session/id')
            ?? throw EgypayException::decode($config->name, 'the session response has no session.id');
        $checkoutUrl = $config->get('checkout_url');
        $url = $checkoutUrl === null ? "https://www.merchant.geidea.net/hpp/checkout/?{$session}" : $checkoutUrl.$session;

        return new Checkout(
            $config->name,
            $request->reference,
            $session,
            PaymentStatus::Pending,
            CheckoutAction::hostedSession($session, $url, $config->get('script_url') ?? 'https://www.merchant.geidea.net/hpp/geideaCheckout.min.js', null),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $orderId = $payment->requireTransactionId($config->name);
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->get(self::api($config)."/pgw/api/v1/direct/order/{$orderId}", self::basic($config)));
        $order = is_array($response->body) && array_key_exists('order', $response->body) ? $response->body['order'] : null;
        [$status, $rawStatus] = self::statusOf($order);
        $inquiry = new Inquiry($status, $rawStatus);
        $inquiry->reference = Json::text($order, '/merchantReferenceId') ?? $payment->reference;
        $inquiry->providerReference = $payment->providerReference;
        $inquiry->transactionId = Json::text($order, '/orderId');
        $inquiry->amount = self::moneyOf($order);
        $refunded = is_array($order) && array_key_exists('totalRefundedAmount', $order)
            ? self::major($order['totalRefundedAmount'], $payment->amount->currency)
            : null;
        $inquiry->refunded = $refunded !== null && $refunded->minor > 0 ? $refunded : null;
        $inquiry->method = self::methodOf($order);
        $inquiry->raw = $http->redact($response->body);

        return $inquiry;
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $orderId = $payment->requireTransactionId($config->name);
        $publicKey = $config->require('public_key');
        $password = $config->secret('api_password');
        $amount = $request->amount->toDecimal();
        $timestamp = self::timestamp();
        $signature = Signature::hmacSha256Base64($password, $timestamp.$publicKey.$amount.$orderId);
        $body = [
            'orderId' => $orderId,
            'refundAmount' => self::number($amount),
            'timestamp' => $timestamp,
            'signature' => $signature,
        ];

        return $this->operate($config, $config->get('refund_path') ?? '/pgw/api/v2/direct/refund', $body, $request->amount);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $orderId = $payment->requireTransactionId($config->name);

        // The documented void request has `orderId` (and an optional `callbackUrl`) only.
        return $this->operate($config, '/pgw/api/v3/direct/void', ['orderId' => $orderId], $payment->amount);
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $orderId = $payment->requireTransactionId($config->name);

        // `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
        return $this->operate($config, '/pgw/api/v1/direct/cancel', ['orderId' => $orderId, 'reason' => 'CancelledByUser'], $payment->amount);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $password = $config->secret('api_password');
        $publicKey = $config->require('public_key');
        $payload = $request->json($config->name);
        $received = Json::text($payload, '/signature') ?? throw EgypayException::missingSignature($config->name);
        if (! is_array($payload) || ! array_key_exists('order', $payload)) {
            throw EgypayException::decode($config->name, 'the callback has no `order`');
        }
        $order = $payload['order'];
        $timestamp = Json::firstText($payload, ['/timeStamp', '/timestamp']) ?? '';
        $expected = Signature::hmacSha256Base64($password, self::callbackString($publicKey, $order, $timestamp));
        if (! Signature::exactEq($expected, $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        [$status, $rawStatus] = self::statusOf($order);
        $orderId = Json::text($order, '/orderId') ?? '';
        $event = new WebhookEvent($config->name, $status, $rawStatus, "{$orderId}:{$rawStatus}");
        $event->kind = match ($status) {
            PaymentStatus::Refunded, PaymentStatus::PartiallyRefunded => WebhookKind::Refund,
            PaymentStatus::Voided => WebhookKind::Void,
            default => WebhookKind::Payment,
        };
        $event->reference = Json::text($order, '/merchantReferenceId');
        $event->transactionId = $orderId === '' ? null : $orderId;
        $amount = self::moneyOf($order);
        if ($event->kind === WebhookKind::Refund) {
            $refunded = is_array($order) && array_key_exists('totalRefundedAmount', $order)
                ? self::major($order['totalRefundedAmount'], $amount === null ? Currency::egp() : $amount->currency)
                : null;
            $event->amount = $refunded !== null && $refunded->minor > 0 ? $refunded : $amount;
        } else {
            $event->amount = $amount;
        }
        $event->method = self::methodOf($order);
        $event->raw = Redactor::value($payload, $config->secretValues());

        return $event;
    }

    /** @param  array<string, mixed>  $body */
    private function operate(DriverConfig $config, string $path, array $body, Money $amount): OperationResult
    {
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(self::api($config).$path, self::basic($config), $body));

        return new OperationResult(
            OperationStatus::Succeeded,
            Json::firstText($response->body, ['/order/orderId', '/orderId']),
            $amount,
            $http->redact($response->body),
        );
    }

    private static function api(DriverConfig $config): string
    {
        return $config->baseUrl(self::API, self::API);
    }

    /** @return array<string, string> */
    private static function basic(DriverConfig $config): array
    {
        $publicKey = $config->require('public_key');
        $password = $config->secret('api_password');

        return ['Authorization' => 'Basic '.base64_encode("{$publicKey}:{$password}")];
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/detailedResponseCode', '/responseCode']),
            Json::firstText($body, ['/detailedResponseMessage', '/responseMessage', '/title']),
        ];
    }

    private static function ensureOk(HttpClient $http, HttpResponse $response): HttpResponse
    {
        $response = $http->ensure($response, self::errorFields(...));
        $code = Json::text($response->body, '/responseCode');
        if ($code !== null && $code !== '000') {
            throw $http->providerError($response, self::errorFields(...));
        }

        return $response;
    }

    /** A decimal amount as the JSON number Geidea takes. */
    private static function number(string $decimal): int|float
    {
        return str_contains($decimal, '.') ? (float) $decimal : (int) $decimal;
    }

    /** A major-unit amount with exactly two decimals, as Geidea signs it. */
    private static function twoDp(mixed $value): string
    {
        try {
            return Money::fromJsonMajor($value, Currency::egp())->toDecimal();
        } catch (Throwable) {
            return Json::valueText($value);
        }
    }

    private static function major(mixed $value, Currency $currency): ?Money
    {
        try {
            return Money::fromJsonMajor($value, $currency);
        } catch (Throwable) {
            return null;
        }
    }

    private static function moneyOf(mixed $order): ?Money
    {
        if (! is_array($order) || ! array_key_exists('amount', $order)) {
            return null;
        }
        $code = Json::text($order, '/currency');
        $currency = Currency::egp();
        if ($code !== null) {
            try {
                $currency = Currency::of($code);
            } catch (Throwable) {
                $currency = Currency::egp();
            }
        }

        return self::major($order['amount'], $currency);
    }

    private static function methodOf(mixed $order): ?PaymentMethod
    {
        $kind = Json::firstText($order, ['/paymentMethod/type', '/transactions/0/paymentMethod/type', '/paymentMethod/brand']);
        if ($kind === null) {
            return null;
        }

        return match ($kind = strtolower($kind)) {
            'card', 'visa', 'mastercard' => PaymentMethod::card(),
            'meeza', 'meezadigital' => PaymentMethod::meeza(),
            'valu' => PaymentMethod::valu(),
            'applepay', 'apple_pay' => PaymentMethod::applePay(),
            'wallet' => PaymentMethod::wallet('any'),
            default => PaymentMethod::other($kind),
        };
    }

    /**
     * Every object's keys in byte order, at every depth (how the metadata is serialized).
     *
     * @param  array<mixed>  $value
     * @return array<mixed>
     */
    private static function sortedKeys(array $value): array
    {
        if (! array_is_list($value)) {
            ksort($value, SORT_STRING);
        }

        return array_map(fn ($item) => is_array($item) ? Json::map(self::sortedKeys($item)) : $item, $value);
    }
}
