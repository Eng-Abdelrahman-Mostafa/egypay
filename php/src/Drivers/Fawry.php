<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Item;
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
 * FawryPay: reference codes paid at Fawry outlets (`PAYATFAWRY`), wallet request-to-pay
 * (`MWALLET`), valU, the hosted checkout for cards and everything else, status v2, refunds,
 * cancelling unpaid references and the V2 server notification.
 *
 * Credentials: `secure_key`. Options: `merchant_code`, `base_url` (the server APIs),
 * `checkout_base_url` (the hosted checkout; defaults to `base_url` when that is set),
 * `charge_path`, `checkout_init_path`. Fawry signs with plain SHA-256 over the concatenated
 * fields followed by the secure key.
 */
final class Fawry extends AbstractGateway
{
    public function name(): string
    {
        return 'fawry';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secure_key'],
            ['merchant_code', 'base_url', 'checkout_base_url', 'charge_path', 'checkout_init_path'],
            ['secure_key', 'merchant_code'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Cancel, Operation::Webhook],
            ['fawry_reference', 'card', 'wallet', 'bnpl'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /** Normalise a Fawry order status (any letter case). */
    public static function statusOf(string $raw): PaymentStatus
    {
        return match (strtoupper($raw)) {
            'PAID', 'DELIVERED' => PaymentStatus::Paid,
            'CANCELED', 'CANCELLED' => PaymentStatus::Cancelled,
            'REFUNDED' => PaymentStatus::Refunded,
            'PARTIAL_REFUNDED', 'PARTIALLY_REFUNDED' => PaymentStatus::PartiallyRefunded,
            'EXPIRED' => PaymentStatus::Expired,
            'FAILED' => PaymentStatus::Failed,
            default => PaymentStatus::Pending,
        };
    }

    /** The string a V2 server notification is signed over (without the secure key). */
    public static function notificationString(mixed $payload): string
    {
        $field = fn (string $key): string => Json::text($payload, "/{$key}") ?? '';

        return $field('fawryRefNumber')
            .$field('merchantRefNumber')
            .self::twoDp(Json::at($payload, '/paymentAmount'))
            .self::twoDp(Json::at($payload, '/orderAmount'))
            .$field('orderStatus')
            .$field('paymentMethod')
            .$field('paymentRefrenceNumber');
    }

    /**
     * The hosted-checkout signature string (without the secure key): merchant code, reference,
     * customer profile id, return URL, then `itemId + quantity + price` for each item sorted by id.
     *
     * @param  list<Item>  $items
     */
    public static function checkoutString(string $merchantCode, string $reference, string $profile, string $returnUrl, array $items): string
    {
        $sorted = $items;
        usort($sorted, fn (Item $a, Item $b) => strcmp($a->id, $b->id));
        $message = $merchantCode.$reference.$profile.$returnUrl;
        foreach ($sorted as $item) {
            $message .= $item->id.$item->quantity.$item->unitPrice->toDecimal();
        }

        return $message;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $key = $config->secret('secure_key');
        $merchant = $config->require('merchant_code');
        $profile = $request->customer->id ?? '';
        $items = $request->itemsOrTotal();
        $http = new HttpClient($config);
        $expiry = $request->expiresIn === null
            ? null
            : Carbon::now()->getTimestampMs() + max(0, $request->expiresIn) * 1000;

        $primary = $request->primaryMethod();
        $chargeMethod = match (true) {
            $primary === null => null,
            $primary->type === 'fawry_reference' => 'PAYATFAWRY',
            $primary->type === 'wallet' => 'MWALLET',
            $primary->type === 'bnpl' && $primary->detail === 'valu' => 'VALU',
            default => null,
        };

        if ($chargeMethod !== null) {
            return $this->charge($config, $request, $http, $chargeMethod, $key, $merchant, $profile, $items, $expiry);
        }

        // Hosted checkout: cards, and every method the merchant enabled.
        $returnUrl = $request->returnUrl ?? throw EgypayException::invalidRequest('the Fawry hosted checkout needs a return URL');
        $signature = Signature::sha256Hex(self::checkoutString($merchant, $request->reference, $profile, $returnUrl, $items).$key);
        $body = [
            'merchantCode' => $merchant,
            'merchantRefNum' => $request->reference,
            'customerMobile' => $request->customer->phone,
            'customerEmail' => $request->customer->email,
            'customerName' => $request->customer->fullName(),
            'customerProfileId' => $profile,
            'language' => self::language($request->language),
            'chargeItems' => self::chargeItems($items),
            'returnUrl' => $returnUrl,
            'authCaptureModePayment' => false,
            'signature' => $signature,
        ];
        if ($primary !== null && in_array($primary->type, ['card', 'meeza'], true)) {
            $body['paymentMethod'] = 'CARD';
        }
        if ($expiry !== null) {
            $body['paymentExpiry'] = $expiry;
        }
        if ($request->webhookUrl !== null) {
            $body['orderWebHookUrl'] = $request->webhookUrl;
        }
        $path = $config->get('checkout_init_path') ?? '/fawrypay-api/api/payments/init';
        $response = $http->ensure($http->postJson(self::checkoutBase($config).$path, [], $body), self::errorFields(...));
        $answer = match (true) {
            is_string($response->body) => trim(trim($response->body), '"'),
            is_int($response->body) => (string) $response->body,
            is_float($response->body) => Json::number($response->body),
            default => Json::firstText($response->body, ['/paymentId', '/payment-id', '/url']) ?? '',
        };
        if ($answer === '') {
            throw EgypayException::decode($config->name, 'the checkout init response has no payment id');
        }
        if (str_starts_with($answer, 'http')) {
            $url = $answer;
            $paymentId = null;
            $query = parse_url($answer, PHP_URL_QUERY);
            if (is_string($query)) {
                foreach (IncomingRequest::parsePairs($query) as [$name, $value]) {
                    if ($name === 'payment-id') {
                        $paymentId = $value;
                        break;
                    }
                }
            }
        } else {
            $url = self::checkoutBase($config)."/atfawry/plugin/?payment-id={$answer}&locale={$request->language->value}&mode=SEPARATED";
            $paymentId = $answer;
        }

        return new Checkout(
            $config->name,
            $request->reference,
            $paymentId,
            PaymentStatus::Pending,
            CheckoutAction::redirect($url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    /**
     * A server-to-server charge: a reference code, a wallet request-to-pay or a valU payment.
     *
     * @param  list<Item>  $items
     */
    private function charge(
        DriverConfig $config,
        CheckoutRequest $request,
        HttpClient $http,
        string $method,
        string $key,
        string $merchant,
        string $profile,
        array $items,
        ?int $expiry,
    ): Checkout {
        $amount = $request->amount->toDecimal();
        $extra = match ($method) {
            'MWALLET' => $request->optionString('wallet_phone')
                ?? ($request->customer->phone !== '' ? $request->customer->phone : null)
                ?? throw EgypayException::invalidRequest("a Fawry wallet payment needs the customer's phone"),
            'VALU' => $request->optionString('valu_customer_code')
                ?? throw EgypayException::invalidRequest('a Fawry valU payment needs the `valu_customer_code` option'),
            default => '',
        };
        $body = [
            'merchantCode' => $merchant,
            'merchantRefNum' => $request->reference,
            'customerProfileId' => $profile,
            'customerName' => $request->customer->fullName(),
            'customerMobile' => $request->customer->phone,
            'customerEmail' => $request->customer->email,
            'paymentMethod' => $method,
            'amount' => $amount,
            'currencyCode' => $request->amount->currency->code,
            'language' => self::language($request->language),
            'description' => $request->description ?? $request->reference,
            'chargeItems' => self::chargeItems($items),
            'signature' => self::sign([$merchant, $request->reference, $profile, $method, $amount, $extra], $key),
        ];
        if ($method === 'MWALLET') {
            $body['debitMobileWalletNo'] = $extra;
        } elseif ($method === 'VALU') {
            $body['valuCustomerCode'] = $extra;
        }
        if ($expiry !== null) {
            $body['paymentExpiry'] = $expiry;
        }
        if ($request->webhookUrl !== null) {
            $body['orderWebHookUrl'] = $request->webhookUrl;
        }
        $path = $config->get('charge_path') ?? '/ECommerceWeb/Fawry/payments/charge';
        $response = $http->ensure($http->postJson(self::base($config).$path, [], $body), self::errorFields(...));
        $code = Json::text($response->body, '/statusCode');
        if ($code !== null && $code !== '200') {
            throw $http->providerError($response, self::errorFields(...));
        }
        $referenceNumber = Json::text($response->body, '/referenceNumber');
        $action = match ($method) {
            'PAYATFAWRY' => CheckoutAction::referenceCode(
                $referenceNumber ?? throw EgypayException::decode($config->name, 'the charge has no referenceNumber'),
                'fawry',
                Json::firstText($response->body, ['/expirationTime', '/paymentExpiry']),
                null,
            ),
            'MWALLET' => CheckoutAction::awaitApproval('wallet', self::walletQr(Json::text($response->body, '/walletQr'))),
            default => CheckoutAction::awaitApproval('valu', null),
        };

        return new Checkout(
            $config->name,
            $request->reference,
            $referenceNumber,
            $method === 'PAYATFAWRY' ? PaymentStatus::Pending : PaymentStatus::RequiresAction,
            $action,
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $key = $config->secret('secure_key');
        $merchant = $config->require('merchant_code');
        $signature = self::sign([$merchant, $payment->reference], $key);
        $http = new HttpClient($config);
        $response = $http->ensure($http->get(self::base($config).'/ECommerceWeb/Fawry/payments/status/v2', [], [
            ['merchantCode', $merchant],
            ['merchantRefNumber', $payment->reference],
            ['signature', $signature],
        ]), self::errorFields(...));
        $body = $response->body;
        $rawStatus = Json::text($body, '/orderStatus') ?? 'UNKNOWN';
        $method = Json::text($body, '/paymentMethod');

        return new Inquiry(
            self::statusOf($rawStatus),
            $rawStatus,
            reference: Json::text($body, '/merchantRefNumber') ?? $payment->reference,
            providerReference: Json::text($body, '/fawryRefNumber'),
            transactionId: Json::text($body, '/fawryRefNumber'),
            amount: self::money(Json::at($body, '/orderAmount'), $payment->amount->currency),
            refunded: self::money(Json::at($body, '/refundedAmount'), $payment->amount->currency),
            method: $method === null ? null : self::methodOf($method),
            raw: $http->redact($body),
        );
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $key = $config->secret('secure_key');
        $merchant = $config->require('merchant_code');
        $referenceNumber = $payment->transactionId ?? $payment->providerReference
            ?? throw EgypayException::invalidRequest('a Fawry refund needs the Fawry reference number');
        $amount = $request->amount->toDecimal();
        $reason = $request->reason ?? '';
        $body = [
            'merchantCode' => $merchant,
            'referenceNumber' => $referenceNumber,
            'refundAmount' => $amount,
            'reason' => $reason,
            'signature' => self::sign([$merchant, $referenceNumber, $amount, $reason], $key),
        ];
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/ECommerceWeb/Fawry/payments/refund', [], $body), self::errorFields(...));

        return new OperationResult(
            self::succeeded($response->body) ? OperationStatus::Succeeded : OperationStatus::Failed,
            $referenceNumber,
            $request->amount,
            $http->redact($response->body),
        );
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $key = $config->secret('secure_key');
        $merchant = $config->require('merchant_code');
        $order = $payment->transactionId ?? $payment->providerReference
            ?? throw EgypayException::invalidRequest('cancelling needs the Fawry reference number');
        $lang = 'ar-eg';
        $body = [
            'merchantAccount' => $merchant,
            'orderRefNo' => $order,
            'lang' => $lang,
            'signature' => self::sign([$merchant, $order, $lang], $key),
        ];
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/ECommerceWeb/api/orders/cancel-unpaid-order', [], $body), self::errorFields(...));

        return new OperationResult(
            self::succeeded($response->body) ? OperationStatus::Succeeded : OperationStatus::Failed,
            $order,
            $payment->amount,
            $http->redact($response->body),
        );
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $key = $config->secret('secure_key');
        $payload = $request->json($config->name);
        $received = Json::text($payload, '/messageSignature') ?? throw EgypayException::missingSignature($config->name);
        $expected = Signature::sha256Hex(self::notificationString($payload).$key);
        if (! Signature::hexEq($expected, $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $rawStatus = Json::text($payload, '/orderStatus') ?? '';
        $status = self::statusOf($rawStatus);
        $fawryRef = Json::text($payload, '/fawryRefNumber') ?? '';
        $method = Json::text($payload, '/paymentMethod');
        $providerReference = $fawryRef === '' ? null : $fawryRef;

        return new WebhookEvent(
            $config->name,
            $status,
            $rawStatus,
            $fawryRef.':'.strtoupper($rawStatus),
            kind: in_array($status, [PaymentStatus::Refunded, PaymentStatus::PartiallyRefunded], true) ? WebhookKind::Refund : WebhookKind::Payment,
            reference: Json::text($payload, '/merchantRefNumber'),
            providerReference: $providerReference,
            transactionId: $providerReference,
            amount: self::money(Json::at($payload, '/orderAmount'), Currency::egp()),
            method: $method === null ? null : self::methodOf($method),
            raw: Redactor::value($payload, $config->secretValues()),
        );
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        $fields = $request->fields();

        return new ReturnOutcome(
            $fields['merchantRefNumber'] ?? $fields['merchantRefNum'] ?? null,
            $fields['referenceNumber'] ?? null,
            false,
        );
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl('https://atfawry.fawrystaging.com', 'https://www.atfawry.com');
    }

    /** The hosted checkout's host (production is `https://atfawry.com`, without `www`). */
    private static function checkoutBase(DriverConfig $config): string
    {
        $url = $config->get('checkout_base_url');
        if ($url !== null) {
            return rtrim($url, '/');
        }

        return $config->baseUrl('https://atfawry.fawrystaging.com', 'https://atfawry.com');
    }

    /** @param  list<string>  $parts */
    private static function sign(array $parts, string $secureKey): string
    {
        return Signature::sha256Hex(implode('', $parts).$secureKey);
    }

    /** A decimal amount as Fawry signs it: exactly two digits after the point. */
    private static function twoDp(mixed $value): string
    {
        return self::money($value, Currency::egp())?->toDecimal() ?? '';
    }

    private static function money(mixed $value, Currency $currency): ?Money
    {
        try {
            return Money::fromJsonMajor($value, $currency);
        } catch (EgypayException) {
            return null;
        }
    }

    private static function methodOf(string $raw): PaymentMethod
    {
        return match (strtoupper($raw)) {
            'PAYATFAWRY' => PaymentMethod::fawryReference(),
            'CARD' => PaymentMethod::card(),
            'MWALLET' => PaymentMethod::wallet('any'),
            'VALU' => PaymentMethod::valu(),
            default => PaymentMethod::other(strtolower($raw)),
        };
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/statusCode', '/code']),
            Json::firstText($body, ['/statusDescription', '/description', '/message']),
        ];
    }

    private static function succeeded(mixed $body): bool
    {
        $code = Json::text($body, '/statusCode');

        return $code === null || $code === '200';
    }

    private static function language(Language $language): string
    {
        return $language === Language::En ? 'en-gb' : 'ar-eg';
    }

    private static function walletQr(?string $qr): ?string
    {
        if ($qr === null) {
            return null;
        }

        return str_starts_with($qr, 'data:') ? $qr : "data:image/png;base64,{$qr}";
    }

    /**
     * @param  list<Item>  $items
     * @return list<array<string, mixed>>
     */
    private static function chargeItems(array $items): array
    {
        return array_map(fn (Item $item) => [
            'itemId' => $item->id,
            'description' => $item->description ?? $item->name,
            'price' => $item->unitPrice->toDecimal(),
            'quantity' => $item->quantity,
        ], $items);
    }
}
