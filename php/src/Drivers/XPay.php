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
use Egypay\Gateway\ReturnOutcome;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\Language;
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

/**
 * XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
 * inquiry, refunds, cancelling an uncaptured payment, and `XPay-Signature` webhooks.
 *
 * Credentials: `secret_key` (`sk_test_…` / `sk_live_…`, sent as `Authorization: Bearer`) and
 * `webhook_secret` (the endpoint's `whsec_…` signing secret). Options: `base_url`
 * (`https://api.xpay.app`), `api_version` (the `X-API-Version` header), `webhook_tolerance`
 * (seconds a webhook's signed timestamp may be off, default 300, `0` turns the check off).
 * One host serves test and live: the key decides. The signature covers the whole raw body and a
 * timestamp. Amounts are in minor units.
 */
final class XPay extends AbstractGateway
{
    /** The webhook signature header: `t=<unix seconds>,v1=<hex>`. */
    public const SIGNATURE_HEADER = 'xpay-signature';

    /** The API version egypay is written against (sent as `X-API-Version`). */
    public const API_VERSION = '2026-12-10';

    /** The replay window XPay's webhook docs ask receivers to enforce, in seconds. */
    public const DEFAULT_TOLERANCE = 300;

    /** The query parameter added to the return URL (XPay fills in the session id). */
    public const RETURN_SESSION_PARAM = 'session_id';

    private const HOST = 'https://api.xpay.app';

    public function name(): string
    {
        return 'xpay';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(['secret_key', 'webhook_secret'], ['base_url', 'api_version', 'webhook_tolerance'], ['secret_key', 'webhook_secret']);
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void, Operation::Webhook],
            ['card', 'fawry_reference', 'bnpl', 'apple_pay'],
            signatureCoversOutcome: true,
            signedTimestamp: true,
            partialRefunds: true,
        );
    }

    /** The bytes a webhook is signed over: `"{t}.{raw body}"`. */
    public static function signedPayload(string $timestamp, string $body): string
    {
        return $timestamp.'.'.$body;
    }

    /** The `XPay-Signature` header for `$body` signed at `$timestamp` with `$secret`. */
    public static function signatureHeader(string $secret, int $timestamp, string $body): string
    {
        $t = (string) $timestamp;

        return "t={$t},v1=".Signature::hmacSha256Hex($secret, self::signedPayload($t, $body));
    }

    /**
     * Split an `XPay-Signature` header into its timestamp and its `v1` signatures (several during a
     * secret rotation); null when either part is missing or the timestamp isn't digits.
     *
     * @return array{0: string, 1: list<string>}|null
     */
    public static function parseSignatureHeader(string $header): ?array
    {
        $timestamp = null;
        $signatures = [];
        foreach (explode(',', $header) as $part) {
            $part = trim($part);
            if (! str_contains($part, '=')) {
                continue;
            }
            [$key, $value] = explode('=', $part, 2);
            if ($key === 't' && $value !== '' && ctype_digit($value)) {
                $timestamp = $value;
            } elseif ($key === 'v1' && $value !== '') {
                $signatures[] = strtolower($value);
            }
        }
        if ($timestamp === null || $signatures === []) {
            return null;
        }

        return [$timestamp, $signatures];
    }

    /** The XPay `paymentMethodTypes` value of a method, or `invalid_request` for one XPay doesn't offer. */
    public static function methodType(PaymentMethod $method): string
    {
        return match (true) {
            $method->type === 'card' => 'card',
            $method->type === 'fawry_reference' => 'fawry',
            $method->type === 'bnpl' && in_array($method->detail, ['valu', 'any'], true) => 'valu',
            $method->type === 'apple_pay' => 'apple_pay',
            $method->type === 'other' => (string) $method->detail,
            default => throw EgypayException::invalidRequest("XPay checkout sessions don't offer {$method} (card, fawry, valu, apple_pay)"),
        };
    }

    /**
     * The status of a Checkout Session: `paymentStatus` says whether the money arrived, `status`
     * whether the customer is done.
     */
    public static function sessionStatus(string $status, string $paymentStatus): PaymentStatus
    {
        if (strtolower($paymentStatus) === 'paid') {
            return PaymentStatus::Paid;
        }

        return strtolower($status) === 'expired' ? PaymentStatus::Expired : PaymentStatus::Pending;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::headers($config);
        $currency = $request->amount->currency->code;
        $types = [];
        foreach ($request->methods as $method) {
            $kind = self::methodType($method);
            if (! in_array($kind, $types, true)) {
                $types[] = $kind;
            }
        }
        $metadata = $request->metadata;
        $metadata['reference'] = $request->reference;
        $afterCompletion = $request->returnUrl === null
            ? ['type' => 'hosted_confirmation']
            : ['type' => 'redirect', 'redirect' => ['url' => self::returnUrlWithSession($request->returnUrl)]];
        $customer = $request->customer;
        $details = [];
        $name = $customer->fullName();
        if (trim($name) !== '') {
            $details['name'] = $name;
        }
        if ($customer->email !== '') {
            $details['email'] = $customer->email;
        }
        if ($customer->phone !== '') {
            $details['phone'] = $customer->phone;
        }
        $lineItems = [];
        foreach ($request->itemsOrTotal() as $item) {
            $lineItems[] = [
                'quantity' => $item->quantity,
                'priceData' => [
                    'currency' => $currency,
                    'unitAmount' => $item->unitPrice->minor,
                    'productData' => ['name' => mb_substr($item->name, 0, 255)],
                ],
            ];
        }
        $body = [
            'mode' => 'payment',
            'uiMode' => 'hosted',
            'currency' => $currency,
            'lineItems' => $lineItems,
            'afterCompletion' => $afterCompletion,
            'locale' => $request->language === Language::Ar ? 'ar' : 'en',
            'metadata' => $metadata,
        ];
        if ($details !== []) {
            $body['customerDetails'] = $details;
        }
        if ($customer->id !== null) {
            $body['externalCustomerId'] = $customer->id;
        }
        if ($types !== []) {
            $body['paymentMethodTypes'] = $types;
        }
        if ($request->expiresIn !== null) {
            // XPay's minimum is 30 minutes.
            $body['expiresAfterMinutes'] = max(30, intdiv($request->expiresIn + 59, 60));
        }
        if ($request->idempotencyKey !== null) {
            $headers['Idempotency-Key'] = $request->idempotencyKey;
        }
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/checkout/sessions', $headers, $body), self::errorFields(...));
        $session = Json::text($response->body, '/id') ?? throw EgypayException::decode($config->name, 'the session has no id');
        $url = Json::text($response->body, '/url') ?? throw EgypayException::decode($config->name, 'the session has no url');

        return new Checkout(
            $config->name,
            $request->reference,
            $session,
            PaymentStatus::Pending,
            CheckoutAction::redirect($url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $sessionId = $payment->requireProviderReference($config->name);
        $http = new HttpClient($config);
        $response = $http->ensure($http->get(self::base($config)."/checkout/sessions/{$sessionId}", self::headers($config)), self::errorFields(...));
        $session = $response->body;
        $rawStatus = (Json::text($session, '/status') ?? '').':'.(Json::text($session, '/paymentStatus') ?? '');

        return new Inquiry(
            self::settledStatus($session),
            $rawStatus,
            reference: Json::text($session, '/metadata/reference') ?? $payment->reference,
            providerReference: $sessionId,
            transactionId: Json::firstText($session, ['/paymentIntentId', '/paymentIntent/id']),
            amount: self::sessionAmount($session, $payment->amount->currency),
            method: self::sessionMethod($session),
            raw: $http->redact($response->body),
        );
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $intent = $payment->requireTransactionId($config->name);
        $body = [
            'paymentIntentId' => $intent,
            'amount' => $request->amount->minor,
            'reason' => 'requested_by_customer',
            'metadata' => ['reference' => $payment->reference, 'refund' => $request->refundReference],
        ];
        if ($request->reason !== null) {
            $body['description'] = mb_substr($request->reason, 0, 500);
        }
        $headers = self::headers($config);
        $headers['Idempotency-Key'] = $request->refundReference;
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/refunds', $headers, $body), self::errorFields(...));
        $status = match (strtolower(Json::text($response->body, '/status') ?? '')) {
            'succeeded' => OperationStatus::Succeeded,
            'failed', 'canceled', 'cancelled' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };

        return new OperationResult($status, Json::text($response->body, '/id'), $request->amount, $http->redact($response->body));
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $intent = $payment->requireTransactionId($config->name);
        $http = new HttpClient($config);
        $body = ['cancellationReason' => 'requested_by_customer'];
        $response = $http->ensure($http->postJson(self::base($config)."/payment-intents/{$intent}/cancel", self::headers($config), $body), self::errorFields(...));
        $status = match (strtolower(Json::text($response->body, '/status') ?? '')) {
            'canceled', 'cancelled' => OperationStatus::Succeeded,
            'processing' => OperationStatus::Pending,
            default => OperationStatus::Failed,
        };

        return new OperationResult($status, Json::text($response->body, '/id'), $payment->amount, $http->redact($response->body));
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $secret = $config->secret('webhook_secret');
        $header = $request->headerValue(self::SIGNATURE_HEADER);
        if ($header === null || trim($header) === '') {
            throw EgypayException::missingSignature($config->name);
        }
        $parsed = self::parseSignatureHeader($header) ?? throw EgypayException::invalidSignature($config->name);
        [$timestamp, $signatures] = $parsed;
        $expected = Signature::hmacSha256Hex($secret, self::signedPayload($timestamp, $request->body));
        $verified = false;
        foreach ($signatures as $candidate) {
            if (Signature::hexEq($expected, $candidate)) {
                $verified = true;
            }
        }
        if (! $verified) {
            throw EgypayException::invalidSignature($config->name);
        }
        $signedAt = self::parseTimestamp($timestamp) ?? throw EgypayException::invalidSignature($config->name);
        $window = self::tolerance($config);
        if ($window > 0 && abs(Carbon::now()->getTimestamp() - $signedAt) > $window) {
            throw EgypayException::staleCallback($config->driver);
        }

        $event = $request->json($config->name);
        $id = Json::text($event, '/id') ?? '';
        $kindName = Json::text($event, '/type') ?? '';
        $object = Json::at($event, '/data/object');
        $fallback = Currency::egp();
        [$kind, $status] = match (true) {
            in_array($kindName, ['checkout.session.completed', 'checkout.session.async_payment_succeeded'], true) => [WebhookKind::Payment, self::settledStatus($object)],
            $kindName === 'checkout.session.async_payment_failed' => [WebhookKind::Payment, PaymentStatus::Failed],
            $kindName === 'checkout.session.expired' => [WebhookKind::Payment, PaymentStatus::Expired],
            $kindName === 'payment_intent.canceled' => [WebhookKind::Payment, PaymentStatus::Cancelled],
            $kindName === 'charge.refunded' => [WebhookKind::Refund, self::refundStatus($object)],
            // A refund that failed or is still in flight leaves the payment as it was.
            str_starts_with($kindName, 'refund.') => [WebhookKind::Refund, PaymentStatus::Paid],
            // Anything else changes nothing.
            default => [WebhookKind::Payment, PaymentStatus::Pending],
        };
        $parsed = new WebhookEvent($config->name, $status, $kindName, $id === '' ? "{$kindName}:{$signedAt}" : $id, kind: $kind, signedAt: $signedAt);
        switch (Json::text($object, '/object') ?? '') {
            case 'checkout.session':
                $parsed->reference = Json::text($object, '/metadata/reference');
                $parsed->providerReference = Json::text($object, '/id');
                $parsed->transactionId = Json::firstText($object, ['/paymentIntentId', '/paymentIntent/id']);
                $parsed->amount = self::sessionAmount($object, $fallback);
                $parsed->method = self::sessionMethod($object);
                break;
            case 'payment_intent':
                $parsed->reference = Json::text($object, '/metadata/reference');
                $parsed->providerReference = Json::text($object, '/checkoutSessionId');
                $parsed->transactionId = Json::text($object, '/id');
                break;
            case 'charge':
                $parsed->transactionId = Json::text($object, '/paymentIntentId');
                if ($kind === WebhookKind::Refund) {
                    $refunded = self::integer($object, 'amountRefunded');
                    $parsed->amount = $refunded === null ? null : new Money($refunded, self::currencyOf($object, $fallback));
                }
                break;
            case 'refund':
                $parsed->transactionId = Json::text($object, '/paymentIntentId');
                break;
        }
        $parsed->raw = Redactor::value($event, $config->secretValues());

        return $parsed;
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        // XPay signs nothing on the return: it only says which session to ask about.
        $session = $request->fields()[self::RETURN_SESSION_PARAM] ?? null;
        if ($session === '' || ($session !== null && str_contains($session, '{'))) {
            $session = null;
        }

        return new ReturnOutcome(null, $session, false);
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl(self::HOST, self::HOST);
    }

    /** @return array<string, string> */
    private static function headers(DriverConfig $config): array
    {
        return [
            'Authorization' => 'Bearer '.$config->secret('secret_key'),
            'X-API-Version' => $config->get('api_version') ?? self::API_VERSION,
        ];
    }

    private static function returnUrlWithSession(string $url): string
    {
        $separator = str_contains($url, '?') ? '&' : '?';

        return $url.$separator.self::RETURN_SESSION_PARAM.'={CHECKOUT_SESSION_ID}';
    }

    private static function tolerance(DriverConfig $config): int
    {
        $value = $config->get('webhook_tolerance');
        if ($value !== null && ctype_digit($value) && (strlen($value) < 19 || (strlen($value) === 19 && strcmp($value, '9223372036854775807') <= 0))) {
            return (int) $value;
        }

        return self::DEFAULT_TOLERANCE;
    }

    private static function parseTimestamp(string $timestamp): ?int
    {
        $digits = ltrim($timestamp, '0');
        if ($digits === '') {
            return 0;
        }
        if (strlen($digits) > 19 || (strlen($digits) === 19 && strcmp($digits, '9223372036854775807') > 0)) {
            return null;
        }

        return (int) $digits;
    }

    /** An integer member (a JSON integer only), or null. */
    private static function integer(mixed $value, string $key): ?int
    {
        return is_array($value) && array_key_exists($key, $value) && is_int($value[$key]) ? $value[$key] : null;
    }

    private static function methodOf(string $value): PaymentMethod
    {
        $value = strtolower($value);

        return match ($value) {
            'card' => PaymentMethod::card(),
            'fawry' => PaymentMethod::fawryReference(),
            'valu' => PaymentMethod::valu(),
            'apple_pay' => PaymentMethod::applePay(),
            default => PaymentMethod::other($value),
        };
    }

    /**
     * The status a session reports once its payment intent and latest charge are read: a
     * `requires_capture` intent is authorised, a `canceled` one cancelled, and refunds come from
     * the charge's `amountRefunded`.
     */
    private static function settledStatus(mixed $session): PaymentStatus
    {
        $status = self::sessionStatus(Json::text($session, '/status') ?? '', Json::text($session, '/paymentStatus') ?? '');
        $intent = Json::at($session, '/paymentIntent');
        $intentStatus = strtolower(Json::text($intent, '/status') ?? '');
        if ($status !== PaymentStatus::Paid) {
            if (in_array($intentStatus, ['requires_capture', 'uncaptured'], true)) {
                $status = PaymentStatus::Authorized;
            } elseif (in_array($intentStatus, ['canceled', 'cancelled'], true)) {
                $status = PaymentStatus::Cancelled;
            }
        }
        if ($status === PaymentStatus::Paid) {
            $charge = Json::at($intent, '/latestCharge');
            $amount = self::integer($charge, 'amount') ?? 0;
            $refunded = self::integer($charge, 'amountRefunded') ?? 0;
            if ($refunded > 0) {
                $status = $amount > 0 && $refunded >= $amount ? PaymentStatus::Refunded : PaymentStatus::PartiallyRefunded;
            }
        }

        return $status;
    }

    private static function refundStatus(mixed $charge): PaymentStatus
    {
        $amount = self::integer($charge, 'amount') ?? 0;
        $refunded = self::integer($charge, 'amountRefunded') ?? 0;

        return $amount > 0 && $refunded >= $amount ? PaymentStatus::Refunded : PaymentStatus::PartiallyRefunded;
    }

    private static function currencyOf(mixed $value, Currency $fallback): Currency
    {
        $code = Json::text($value, '/currency');
        if ($code === null) {
            return $fallback;
        }
        try {
            return Currency::of($code);
        } catch (EgypayException) {
            return $fallback;
        }
    }

    /** What the customer paid for the goods: `amountTotal` less a platform fee passed through. */
    private static function sessionAmount(mixed $session, Currency $fallback): ?Money
    {
        $total = self::integer($session, 'amountTotal');
        if ($total === null) {
            return null;
        }
        $fee = self::integer(Json::at($session, '/totalDetails'), 'amountPlatformFee') ?? 0;

        return new Money($total - $fee, self::currencyOf($session, $fallback));
    }

    private static function sessionMethod(mixed $session): ?PaymentMethod
    {
        $kind = Json::firstText($session, ['/paymentIntent/paymentMethod/type', '/paymentIntent/latestCharge/paymentMethodDetails/type']);

        return $kind === null ? null : self::methodOf($kind);
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/error/code', '/error/type']),
            Json::firstText($body, ['/error/message', '/message']),
        ];
    }
}
