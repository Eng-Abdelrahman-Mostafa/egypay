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
use stdClass;
use Throwable;

/**
 * OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.
 *
 * Credentials: `secret_key` (signs status/refund calls and callbacks). Options: `public_key`,
 * `merchant_id`, `base_url`, `refund_path`, `country` (`EG`).
 */
final class OPay extends AbstractGateway
{
    public function name(): string
    {
        return 'opay';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secret_key'],
            ['public_key', 'merchant_id', 'base_url', 'refund_path', 'country'],
            ['secret_key', 'public_key', 'merchant_id'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Webhook],
            ['card', 'wallet', 'kiosk', 'bnpl', 'bank_installments'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /**
     * The string a callback is signed over.
     *
     * @param  mixed  $payload  the callback's `payload` object
     */
    public static function callbackString(mixed $payload): string
    {
        $field = fn (string $key) => is_array($payload) && array_key_exists($key, $payload) ? Json::valueText($payload[$key]) : '';
        $refunded = self::refunded($payload) ? 't' : 'f';

        return sprintf(
            '{Amount:"%s",Currency:"%s",Reference:"%s",Refunded:%s,Status:"%s",Timestamp:"%s",Token:"%s",TransactionID:"%s"}',
            $field('amount'),
            $field('currency'),
            $field('reference'),
            $refunded,
            $field('status'),
            $field('timestamp'),
            $field('token'),
            $field('transactionId'),
        );
    }

    /** Normalise an OPay status. */
    public static function statusOf(string $raw): PaymentStatus
    {
        return match (strtoupper($raw)) {
            'SUCCESS' => PaymentStatus::Paid,
            'FAIL', 'FAILED' => PaymentStatus::Failed,
            'CLOSE', 'CLOSED' => PaymentStatus::Expired,
            'CANCEL', 'CANCELLED' => PaymentStatus::Cancelled,
            default => PaymentStatus::Pending,
        };
    }

    /**
     * A JSON value with every object's keys in alphabetical order, at every depth: OPay signs
     * the request JSON "sorted according to the alphabetical order of the request keys". Objects
     * come back as stdClass (so `{}` stays an object).
     */
    public static function sorted(mixed $value): mixed
    {
        if ($value instanceof stdClass) {
            $value = get_object_vars($value);
            ksort($value, SORT_STRING);
            $out = new stdClass;
            foreach ($value as $key => $item) {
                $out->{$key} = self::sorted($item);
            }

            return $out;
        }
        if (is_array($value)) {
            if (array_is_list($value)) {
                return array_map(self::sorted(...), $value);
            }
            $out = new stdClass;
            $keys = array_map('strval', array_keys($value));
            sort($keys, SORT_STRING);
            foreach ($keys as $key) {
                $out->{$key} = self::sorted($value[$key]);
            }

            return $out;
        }

        return $value;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $publicKey = $config->require('public_key');
        $merchant = $config->require('merchant_id');
        $returnUrl = $request->returnUrl ?? throw EgypayException::invalidRequest('OPay needs a return URL');
        $webhookUrl = $request->webhookUrl ?? throw EgypayException::invalidRequest('OPay needs a callback (webhook) URL');
        $items = $request->itemsOrTotal();
        $name = $request->description ?? ($items[0]->name ?? $request->reference);
        $body = [
            'country' => self::country($config),
            'reference' => $request->reference,
            'amount' => ['total' => $request->amount->minor, 'currency' => $request->amount->currency->code],
            'returnUrl' => $returnUrl,
            'callbackUrl' => $webhookUrl,
            'cancelUrl' => $request->optionString('cancel_url') ?? $returnUrl,
            'expireAt' => $request->expiresIn === null ? 30 : max(1, intdiv($request->expiresIn + 59, 60)),
            'product' => ['name' => $name, 'description' => $request->description ?? $name],
            'productList' => array_map(fn ($item) => [
                'productId' => $item->id,
                'name' => $item->name,
                'description' => $item->description ?? $item->name,
                'price' => $item->unitPrice->minor,
                'quantity' => $item->quantity,
            ], $items),
            'userInfo' => [
                'userEmail' => $request->customer->email,
                'userId' => $request->customer->id ?? '',
                'userMobile' => $request->customer->phone,
                'userName' => $request->customer->fullName(),
            ],
        ];
        $method = $request->primaryMethod();
        $payMethod = $method === null ? null : self::payMethod($method);
        if ($payMethod !== null) {
            $body['payMethod'] = $payMethod;
        }
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(
            self::base($config).'/api/v1/international/cashier/create',
            ['Authorization' => "Bearer {$publicKey}", 'MerchantId' => $merchant],
            $body,
        ));
        $url = Json::text($response->body, '/data/cashierUrl')
            ?? throw EgypayException::decode($config->name, 'the cashier response has no cashierUrl');

        return new Checkout(
            $config->name,
            $request->reference,
            Json::text($response->body, '/data/orderNo'),
            PaymentStatus::Pending,
            CheckoutAction::redirect($url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $body = ['country' => self::country($config), 'reference' => $payment->reference];
        [$http, $response] = self::signedPost($config, '/api/v1/international/cashier/status', $body, true);
        $response = self::ensureOk($http, $response);
        $data = is_array($response->body) && array_key_exists('data', $response->body) ? $response->body['data'] : null;
        $rawStatus = Json::text($data, '/status') ?? 'UNKNOWN';
        $inquiry = new Inquiry(self::statusOf($rawStatus), $rawStatus);
        $inquiry->reference = Json::text($data, '/reference') ?? $payment->reference;
        $inquiry->providerReference = Json::text($data, '/orderNo');
        $inquiry->transactionId = Json::text($data, '/orderNo');
        $inquiry->amount = is_array($data) && array_key_exists('amount', $data) ? self::amountOf($data['amount']) : null;
        $inquiry->raw = $http->redact($response->body);

        return $inquiry;
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $body = [
            'country' => self::country($config),
            'reference' => $request->refundReference,
            'originalReference' => $payment->reference,
            // The documented request has one amount, the refund's: OPay answers with it as
            // `refundAmount`.
            'amount' => ['total' => $request->amount->minor, 'currency' => $request->amount->currency->code],
        ];
        if ($request->reason !== null) {
            $body['refundReason'] = $request->reason;
        }
        $path = $config->get('refund_path') ?? '/api/v1/international/payment/refund/create';
        [$http, $response] = self::signedPost($config, $path, $body, false);
        $response = self::ensureOk($http, $response);
        $status = match (strtoupper(Json::text($response->body, '/data/orderStatus') ?? '')) {
            'SUCCESS' => OperationStatus::Succeeded,
            'FAIL', 'FAILED', 'CLOSE' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };

        return new OperationResult($status, Json::text($response->body, '/data/orderNo'), $request->amount, $http->redact($response->body));
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $secret = $config->secret('secret_key');
        $body = $request->json($config->name);
        $received = Json::text($body, '/sha512') ?? throw EgypayException::missingSignature($config->name);
        if (! is_array($body) || ! array_key_exists('payload', $body)) {
            throw EgypayException::decode($config->name, 'the callback has no `payload`');
        }
        $payload = $body['payload'];
        $expected = Signature::hmacSha3_512Hex($secret, self::callbackString($payload));
        if (! Signature::hexEq($expected, $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $rawStatus = Json::text($payload, '/status') ?? '';
        // `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly
        // as `callbackString` signs it.
        $refunded = self::refunded($payload);
        $status = $refunded && strcasecmp($rawStatus, 'SUCCESS') === 0 ? PaymentStatus::Refunded : self::statusOf($rawStatus);
        $transaction = Json::text($payload, '/transactionId') ?? '';
        $event = new WebhookEvent($config->name, $status, $rawStatus, "{$transaction}:{$rawStatus}:".($refunded ? 'refund' : 'pay'));
        $event->kind = $refunded ? WebhookKind::Refund : WebhookKind::Payment;
        $event->reference = Json::text($payload, '/reference');
        $event->transactionId = $transaction === '' ? null : $transaction;
        $minor = self::integer(Json::text($payload, '/amount'));
        $event->amount = $minor === null ? null : new Money($minor, self::currency(Json::text($payload, '/currency')));
        $instrument = Json::text($payload, '/instrumentType');
        $event->method = $instrument === null ? null : self::methodOf($instrument);
        $event->raw = Redactor::value($body, $config->secretValues());

        return $event;
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl('https://sandboxapi.opaycheckout.com', 'https://api.opaycheckout.com');
    }

    private static function country(DriverConfig $config): string
    {
        return $config->get('country') ?? 'EG';
    }

    private static function refunded(mixed $payload): bool
    {
        $value = is_array($payload) && array_key_exists('refunded', $payload) ? $payload['refunded'] : null;

        return $value === true || $value === 'true' || $value === 't';
    }

    private static function payMethod(PaymentMethod $method): ?string
    {
        return match ($method->type) {
            'card', 'meeza' => 'BankCard',
            'fawry_reference', 'kiosk' => 'ReferenceCode',
            'bnpl' => match ($method->detail) {
                'valu' => 'VALU',
                'shahry' => 'Shahry',
                default => null,
            },
            'wallet' => $method->detail === 'vodafone_cash' ? 'VodafoneCash' : 'MWALLET',
            'bank_installments' => 'BankInstallment',
            default => null,
        };
    }

    private static function methodOf(string $instrument): PaymentMethod
    {
        return match (strtoupper($instrument)) {
            'BANKCARD', 'CARD' => PaymentMethod::card(),
            'REFERENCECODE' => PaymentMethod::kiosk('any'),
            'VALU' => PaymentMethod::valu(),
            'SHAHRY' => PaymentMethod::bnpl('shahry'),
            'VODAFONECASH' => PaymentMethod::vodafoneCash(),
            'MWALLET', 'BALANCEPAYMENT' => PaymentMethod::wallet('any'),
            'BANKINSTALLMENT' => PaymentMethod::bankInstallments(),
            default => PaymentMethod::other(strtolower($instrument)),
        };
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [Json::firstText($body, ['/code']), Json::firstText($body, ['/message'])];
    }

    private static function ensureOk(HttpClient $http, HttpResponse $response): HttpResponse
    {
        $response = $http->ensure($response, self::errorFields(...));
        $code = Json::text($response->body, '/code');
        if ($code !== null && $code !== '00000') {
            throw $http->providerError($response, self::errorFields(...));
        }

        return $response;
    }

    private static function amountOf(mixed $value): ?Money
    {
        $total = is_array($value) && array_key_exists('total', $value) ? $value['total'] : null;
        $minor = match (true) {
            is_int($total) => $total,
            is_string($total) => self::integer($total),
            default => null,
        };

        return $minor === null ? null : new Money($minor, self::currency(Json::text($value, '/currency')));
    }

    private static function currency(?string $code): Currency
    {
        if ($code === null) {
            return Currency::egp();
        }
        try {
            return Currency::of($code);
        } catch (Throwable) {
            return Currency::egp();
        }
    }

    /** An i64 written in decimal, or null. */
    private static function integer(?string $text): ?int
    {
        if ($text === null || preg_match('/^[+-]?\d+$/', $text) !== 1) {
            return null;
        }
        $digits = ltrim(ltrim($text, '+-'), '0');
        $limit = str_starts_with($text, '-') ? '9223372036854775808' : '9223372036854775807';
        if (strlen($digits) > 19 || (strlen($digits) === 19 && strcmp($digits, $limit) > 0)) {
            return null;
        }

        return (int) $text;
    }

    /**
     * POST the key-sorted JSON, signed with `Authorization: Bearer HMAC_SHA512(secret, body)`.
     *
     * @param  array<string, mixed>  $body
     * @return array{0: HttpClient, 1: HttpResponse}
     */
    private static function signedPost(DriverConfig $config, string $path, array $body, bool $readOnly): array
    {
        $secret = $config->secret('secret_key');
        $merchant = $config->require('merchant_id');
        $raw = Json::encode(self::sorted($body));
        $signature = Signature::hmacSha512Hex($secret, $raw);
        $http = new HttpClient($config);
        $response = $http->postRawJson(
            self::base($config).$path,
            ['Authorization' => "Bearer {$signature}", 'MerchantId' => $merchant],
            $raw,
            $readOnly,
        );

        return [$http, $response];
    }
}
