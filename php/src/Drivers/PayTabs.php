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

/**
 * PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
 * through follow-up transactions, signed IPNs and signed returns.
 *
 * Credentials: `server_key`. Options: `profile_id`, `base_url`
 * (`https://secure-egypt.paytabs.com`; other regions have their own hosts). PayTabs has no
 * separate sandbox host: test profiles are created in the merchant dashboard.
 */
final class PayTabs extends AbstractGateway
{
    /** The IPN signature header. */
    public const SIGNATURE_HEADER = 'signature';

    private const HOST = 'https://secure-egypt.paytabs.com';

    public function name(): string
    {
        return 'paytabs';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(['server_key'], ['profile_id', 'base_url'], ['server_key', 'profile_id']);
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void, Operation::Capture, Operation::Webhook, Operation::Return],
            ['card', 'meeza', 'bnpl', 'kiosk', 'apple_pay'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /**
     * The string a return POST is signed over: every non-empty field but `signature`, sorted by
     * key, encoded like PHP's `http_build_query`.
     *
     * @param  array<array-key, string>  $fields
     */
    public static function returnString(array $fields): string
    {
        ksort($fields, SORT_STRING);
        $parts = [];
        foreach ($fields as $key => $value) {
            $key = (string) $key;
            if ($key === 'signature' || $value === '') {
                continue;
            }
            $parts[] = Signature::phpUrlencode($key).'='.Signature::phpUrlencode($value);
        }

        return implode('&', $parts);
    }

    /** Normalise a `payment_result.response_status` for a transaction type. */
    public static function statusOf(string $responseStatus, string $tranType): PaymentStatus
    {
        $kind = strtolower($tranType);

        return match (strtoupper($responseStatus)) {
            'A' => match ($kind) {
                'refund' => PaymentStatus::Refunded,
                'void', 'release' => PaymentStatus::Voided,
                'auth' => PaymentStatus::Authorized,
                // A `register` only saves the card: never a payment.
                'register' => PaymentStatus::Pending,
                default => PaymentStatus::Paid,
            },
            'H', 'P' => PaymentStatus::Pending,
            'V' => PaymentStatus::Voided,
            'X' => PaymentStatus::Expired,
            'C' => PaymentStatus::Cancelled,
            default => PaymentStatus::Failed,
        };
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::auth($config);
        $amount = self::decimalNumber($request->amount);
        $customer = $request->customer;
        $body = [
            'profile_id' => self::profile($config),
            'tran_type' => $request->optionString('capture') === 'manual' ? 'auth' : 'sale',
            'tran_class' => 'ecom',
            'cart_id' => $request->reference,
            'cart_description' => $request->description ?? $request->reference,
            'cart_currency' => $request->amount->currency->code,
            'cart_amount' => $amount,
            'paypage_lang' => $request->language->value,
            'hide_shipping' => true,
            'customer_details' => [
                'name' => $customer->fullName(),
                'email' => $customer->email,
                'phone' => $customer->phone,
                'street1' => $customer->street ?? 'NA',
                'city' => $customer->city ?? 'Cairo',
                'state' => 'C',
                'country' => $customer->country ?? 'EG',
            ],
        ];
        if ($request->webhookUrl !== null) {
            $body['callback'] = $request->webhookUrl;
        }
        if ($request->returnUrl !== null) {
            $body['return'] = $request->returnUrl;
        }
        $methods = self::paymentMethods($request->methods);
        if ($methods !== []) {
            $body['payment_methods'] = $methods;
        }
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/payment/request', $headers, $body), self::errorFields(...));
        $url = Json::text($response->body, '/redirect_url') ?? throw EgypayException::decode($config->name, 'the response has no redirect_url');

        return new Checkout(
            $config->name,
            $request->reference,
            Json::text($response->body, '/tran_ref'),
            PaymentStatus::Pending,
            CheckoutAction::redirect($url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $body = ['profile_id' => self::profile($config)];
        if ($payment->providerReference !== null) {
            $body['tran_ref'] = $payment->providerReference;
        } else {
            $body['cart_id'] = $payment->reference;
        }
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJsonReadOnly(self::base($config).'/payment/query', self::auth($config), $body), self::errorFields(...));
        // A cart_id query answers with a list; take the latest transaction.
        $transaction = $response->body;
        if (Json::isList($transaction)) {
            $transaction = $transaction === [] ? null : $transaction[count($transaction) - 1];
        }
        $responseStatus = Json::text($transaction, '/payment_result/response_status') ?? '';
        $tranType = Json::text($transaction, '/tran_type') ?? 'sale';

        return new Inquiry(
            $responseStatus === '' ? PaymentStatus::Pending : self::statusOf($responseStatus, $tranType),
            "{$tranType}:{$responseStatus}",
            reference: Json::text($transaction, '/cart_id') ?? $payment->reference,
            providerReference: Json::text($transaction, '/tran_ref'),
            transactionId: Json::text($transaction, '/tran_ref'),
            amount: self::moneyOf($transaction),
            method: self::paymentInfoMethod($transaction),
            raw: $http->redact($response->body),
        );
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        return $this->followUp($config, $payment, 'refund', $request->amount, $request->reason, $request->refundReference);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        return $this->followUp($config, $payment, 'void', $payment->amount, null, $payment->reference);
    }

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult
    {
        return $this->followUp($config, $payment, 'capture', $amount, null, $payment->reference);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $key = $config->secret('server_key');
        $received = $request->headerValue(self::SIGNATURE_HEADER) ?? throw EgypayException::missingSignature($config->name);
        if (! Signature::hexEq(Signature::hmacSha256Hex($key, $request->body), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $body = $request->json($config->name);
        // PayTabs' SDK checks that the IPN belongs to the configured profile before trusting it.
        $expected = $config->get('profile_id');
        $profile = Json::text($body, '/profile_id');
        if ($expected !== null && $profile !== null && trim($expected) !== trim($profile)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $responseStatus = Json::text($body, '/payment_result/response_status') ?? '';
        $tranType = Json::text($body, '/tran_type') ?? 'sale';
        $status = self::statusOf($responseStatus, $tranType);
        $tranRef = Json::text($body, '/tran_ref') ?? '';
        $succeeded = strcasecmp($responseStatus, 'A') === 0;
        // A declined refund or void says nothing new about the payment.
        [$kind, $status] = match (strtolower($tranType)) {
            'refund' => [WebhookKind::Refund, $succeeded ? $status : PaymentStatus::Paid],
            'void', 'release' => [WebhookKind::Void, $succeeded ? $status : PaymentStatus::Paid],
            default => [WebhookKind::Payment, $status],
        };
        $previous = $kind !== WebhookKind::Payment ? Json::text($body, '/previous_tran_ref') : null;

        return new WebhookEvent(
            $config->name,
            $status,
            "{$tranType}:{$responseStatus}",
            "{$tranRef}:{$responseStatus}",
            kind: $kind,
            reference: Json::text($body, '/cart_id'),
            providerReference: $previous ?? $tranRef,
            transactionId: $tranRef === '' ? null : $tranRef,
            amount: self::moneyOf($body),
            method: self::paymentInfoMethod($body),
            raw: Redactor::value($body, $config->secretValues()),
        );
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        $key = $config->secret('server_key');
        $fields = $request->fields();
        $received = $fields['signature'] ?? throw EgypayException::missingSignature($config->name);
        if (! Signature::hexEq(Signature::hmacSha256Hex($key, self::returnString($fields)), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }

        return new ReturnOutcome($fields['cartId'] ?? null, $fields['tranRef'] ?? null, true);
    }

    private function followUp(DriverConfig $config, PaymentRef $payment, string $tranType, Money $amount, ?string $reason, string $cartId): OperationResult
    {
        $tranRef = $payment->transactionId ?? $payment->providerReference
            ?? throw EgypayException::invalidRequest("a PayTabs {$tranType} needs the original tran_ref");
        $body = [
            'profile_id' => self::profile($config),
            'tran_type' => $tranType,
            'tran_class' => 'ecom',
            'cart_id' => $cartId,
            'cart_currency' => $amount->currency->code,
            'cart_amount' => self::decimalNumber($amount),
            'cart_description' => $reason ?? $tranType,
            'tran_ref' => $tranRef,
        ];
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::base($config).'/payment/request', self::auth($config), $body), self::errorFields(...));
        $status = match (Json::text($response->body, '/payment_result/response_status') ?? '') {
            'A' => OperationStatus::Succeeded,
            'H', 'P' => OperationStatus::Pending,
            default => OperationStatus::Failed,
        };

        return new OperationResult($status, Json::text($response->body, '/tran_ref'), $amount, $http->redact($response->body));
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl(self::HOST, self::HOST);
    }

    /** @return array<string, string> */
    private static function auth(DriverConfig $config): array
    {
        return ['Authorization' => $config->secret('server_key')];
    }

    /** The profile id: a number when it is one, the text otherwise. */
    private static function profile(DriverConfig $config): int|string
    {
        $id = $config->require('profile_id');
        if (preg_match('/\A([+-]?)0*(\d+)\z/', $id, $match) !== 1) {
            return $id;
        }
        $limit = $match[1] === '-' ? '9223372036854775808' : '9223372036854775807';
        if (strlen($match[2]) > 19 || (strlen($match[2]) === 19 && strcmp($match[2], $limit) > 0)) {
            return $id;
        }

        return $match[1] === '-' && $match[2] === '9223372036854775808' ? PHP_INT_MIN : (int) ($match[1] === '-' ? '-'.$match[2] : $match[2]);
    }

    /** A decimal amount as a JSON number (`100.0`, or `100` for a currency without decimals). */
    private static function decimalNumber(Money $money): int|float
    {
        $text = $money->toDecimal();

        return str_contains($text, '.') ? (float) $text : (int) $text;
    }

    /**
     * @param  list<PaymentMethod>  $methods
     * @return list<string>
     */
    private static function paymentMethods(array $methods): array
    {
        $out = [];
        foreach ($methods as $method) {
            $value = match ($method->type) {
                'card' => 'creditcard',
                'meeza' => 'meezaqr',
                'bnpl' => 'valu',
                'kiosk' => 'aman',
                'apple_pay' => 'applepay',
                'other' => (string) $method->detail,
                default => null,
            };
            if ($value !== null) {
                $out[] = $value;
            }
        }

        return $out;
    }

    private static function paymentInfoMethod(mixed $value): ?PaymentMethod
    {
        if (! is_array($value) || ! array_key_exists('payment_info', $value)) {
            return null;
        }
        $method = Json::firstText($value['payment_info'], ['/payment_method', '/card_scheme']);
        if ($method === null) {
            return null;
        }
        $method = strtolower($method);

        return match (true) {
            str_contains($method, 'meeza') => PaymentMethod::meeza(),
            str_contains($method, 'valu') => PaymentMethod::valu(),
            str_contains($method, 'aman') => PaymentMethod::aman(),
            str_contains($method, 'apple') => PaymentMethod::applePay(),
            str_contains($method, 'wallet') => PaymentMethod::wallet('any'),
            self::containsAny($method, ['visa', 'mastercard', 'card', 'mada', 'amex']) => PaymentMethod::card(),
            default => PaymentMethod::other($method),
        };
    }

    /** @param  list<string>  $needles */
    private static function containsAny(string $haystack, array $needles): bool
    {
        foreach ($needles as $needle) {
            if (str_contains($haystack, $needle)) {
                return true;
            }
        }

        return false;
    }

    private static function moneyOf(mixed $body): ?Money
    {
        if (! is_array($body)) {
            return null;
        }
        $code = Json::firstText($body, ['/cart_currency', '/tran_currency']);
        $currency = Currency::egp();
        if ($code !== null) {
            try {
                $currency = Currency::of($code);
            } catch (EgypayException) {
                $currency = Currency::egp();
            }
        }
        if (array_key_exists('cart_amount', $body)) {
            $value = $body['cart_amount'];
        } elseif (array_key_exists('tran_total', $body)) {
            $value = $body['tran_total'];
        } else {
            return null;
        }
        try {
            return Money::fromJsonMajor($value, $currency);
        } catch (EgypayException) {
            return null;
        }
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/code', '/payment_result/response_code']),
            Json::firstText($body, ['/message', '/payment_result/response_message']),
        ];
    }
}
