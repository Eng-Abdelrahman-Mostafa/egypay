<?php

declare(strict_types=1);

namespace Egypay\Drivers\Paymob;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Item;
use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\ReturnOutcome;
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

/**
 * The Paymob Accept API shared by the `paymob` (Intention API) and `paymob_legacy` drivers:
 * callback HMACs, transaction statuses, integration ids, inquiries, refunds and voids.
 */
final class Accept
{
    public const DEFAULT_BASE = 'https://accept.paymob.com';

    /** The fields of a transaction callback, in the order Paymob concatenates them for the HMAC. */
    public const HMAC_FIELDS = [
        'amount_cents',
        'created_at',
        'currency',
        'error_occured',
        'has_parent_transaction',
        'id',
        'integration_id',
        'is_3d_secure',
        'is_auth',
        'is_capture',
        'is_refunded',
        'is_standalone_payment',
        'is_voided',
        'order.id',
        'owner',
        'pending',
        'source_data.pan',
        'source_data.sub_type',
        'source_data.type',
        'success',
    ];

    /** The boolean HMAC fields: they sign `true` only for JSON `true`, otherwise `false`. */
    public const HMAC_BOOLEAN_FIELDS = [
        'error_occured',
        'has_parent_transaction',
        'is_3d_secure',
        'is_auth',
        'is_capture',
        'is_refunded',
        'is_standalone_payment',
        'is_voided',
        'pending',
        'success',
    ];

    /** The fields of a TOKEN callback, in signing order. */
    private const TOKEN_FIELDS = ['card_subtype', 'created_at', 'email', 'id', 'masked_pan', 'merchant_id', 'order_id', 'token'];

    /** The API base URL (the `base_url` option or Paymob's host). */
    public static function base(DriverConfig $config): string
    {
        return $config->baseUrl(self::DEFAULT_BASE, self::DEFAULT_BASE);
    }

    /** The string Paymob signs for a transaction object (the POST callback's `obj`). */
    public static function transactionHmacString(mixed $obj): string
    {
        $message = '';
        foreach (self::HMAC_FIELDS as $field) {
            $value = Json::at($obj, '/'.str_replace('.', '/', $field));
            if (in_array($field, self::HMAC_BOOLEAN_FIELDS, true)) {
                $message .= $value === true ? 'true' : 'false';
            } else {
                $message .= Json::valueText($value);
            }
        }

        return $message;
    }

    /**
     * The string Paymob signs for the GET return (flat query keys; the order id arrives as
     * `order` or `order_id`).
     *
     * @param  array<string, string>  $query
     */
    public static function returnHmacString(array $query): string
    {
        $message = '';
        foreach (self::HMAC_FIELDS as $field) {
            $message .= $field === 'order.id'
                ? ($query['order'] ?? $query['order_id'] ?? '')
                : ($query[$field] ?? '');
        }

        return $message;
    }

    /**
     * The normalised status of a Paymob transaction object and its raw label.
     *
     * @return array{0: PaymentStatus, 1: string}
     */
    public static function transactionStatus(mixed $obj): array
    {
        $amount = self::int($obj, '/amount_cents') ?? 0;
        $refunded = self::int($obj, '/refunded_amount_cents') ?? 0;
        if (self::flag($obj, '/is_voided')) {
            return [PaymentStatus::Voided, 'voided'];
        }
        if (self::flag($obj, '/is_refunded')) {
            return $refunded > 0 && $refunded < $amount
                ? [PaymentStatus::PartiallyRefunded, 'partially_refunded']
                : [PaymentStatus::Refunded, 'refunded'];
        }
        if (self::flag($obj, '/success')) {
            if (self::flag($obj, '/is_auth') && ! self::flag($obj, '/is_capture')) {
                return [PaymentStatus::Authorized, 'authorized'];
            }

            return [PaymentStatus::Paid, 'success'];
        }
        if (self::flag($obj, '/pending')) {
            return [PaymentStatus::Pending, 'pending'];
        }

        return [PaymentStatus::Failed, 'failed'];
    }

    /**
     * The integration ids to offer for the requested methods (all bare ids, or every id, when
     * none is requested).
     *
     * @param  list<PaymentMethod>  $methods
     * @return list<int|string>
     */
    public static function integrationIds(DriverConfig $config, array $methods): array
    {
        $raw = $config->require('integration_ids');
        $bare = [];
        $byKind = [];
        foreach (explode(',', $raw) as $entry) {
            $entry = trim($entry);
            if ($entry === '') {
                continue;
            }
            if (str_contains($entry, '=')) {
                [$kind, $id] = explode('=', $entry, 2);
                $byKind[] = [strtolower(trim($kind)), trim($id)];
            } else {
                $bare[] = $entry;
            }
        }
        if ($methods === []) {
            $ids = $bare !== [] ? $bare : array_map(fn (array $pair) => $pair[1], $byKind);
        } else {
            $ids = [];
            foreach ($methods as $method) {
                if ($method->type === 'other') {
                    $ids[] = (string) $method->detail;

                    continue;
                }
                $keys = match ($method->type) {
                    'card' => ['card'],
                    'meeza' => ['meeza', 'card'],
                    'wallet' => ['wallet'],
                    'kiosk', 'fawry_reference' => ['kiosk'],
                    'bank_installments' => ['installments'],
                    'apple_pay' => ['apple_pay'],
                    'instapay' => ['instapay'],
                    'bnpl' => [(string) $method->detail],
                    default => [],
                };
                $found = null;
                foreach ($byKind as [$kind, $id]) {
                    if (in_array($kind, $keys, true)) {
                        $found = $id;
                        break;
                    }
                }
                if ($found === null) {
                    $key = $keys[0] ?? '';

                    throw EgypayException::invalidRequest("no Paymob integration id is configured for {$method} (set `{$key}=<id>` in integration_ids)");
                }
                $ids[] = $found;
            }
        }
        if ($ids === []) {
            throw EgypayException::notConfigured($config->name, 'integration_ids');
        }

        return array_map(fn (string $id) => self::parseInt($id) ?? $id, $ids);
    }

    /**
     * The billing data Paymob requires (`NA` for anything unknown).
     *
     * @return array<string, string>
     */
    public static function billingData(CheckoutRequest $request): array
    {
        $customer = $request->customer;
        $na = fn (?string $value) => $value === null || $value === '' ? 'NA' : $value;

        return [
            'first_name' => $customer->firstNameOrNa(),
            'last_name' => $customer->lastNameOrNa(),
            'email' => $customer->email === '' ? 'NA' : $customer->email,
            'phone_number' => $customer->phone === '' ? 'NA' : $customer->phone,
            'street' => $na($customer->street),
            'building' => 'NA',
            'floor' => 'NA',
            'apartment' => 'NA',
            'city' => $na($customer->city),
            'country' => $customer->country ?? 'EG',
            'state' => 'NA',
        ];
    }

    /**
     * The order items (`amount_cents` for the legacy API, `amount` for the Intention API).
     *
     * @param  list<Item>  $items
     * @return list<array<string, mixed>>
     */
    public static function items(array $items, bool $legacy): array
    {
        return array_map(fn (Item $item) => [
            'name' => mb_substr($item->name, 0, 50),
            'description' => $item->description ?? mb_substr($item->name, 0, 255),
            'quantity' => $item->quantity,
            $legacy ? 'amount_cents' : 'amount' => $item->unitPrice->minor,
        ], $items);
    }

    /**
     * The secret-key authorization header of the Intention API.
     *
     * @return array<string, string>
     */
    public static function tokenHeader(DriverConfig $config): array
    {
        return ['Authorization' => 'Token '.$config->secret('secret_key')];
    }

    /** A short-lived auth token from the API key. */
    public static function authToken(HttpClient $http, DriverConfig $config): string
    {
        $apiKey = $config->secret('api_key');
        $response = $http->ensure(
            $http->postJsonReadOnly(self::base($config).'/api/auth/tokens', [], ['api_key' => $apiKey]),
            self::errorFields(...),
        );

        return Json::text($response->body, '/token') ?? throw EgypayException::decode($config->name, 'the auth response has no token');
    }

    /**
     * The provider's error code and message from an error body.
     *
     * @return array{string|null, string|null}
     */
    public static function errorFields(mixed $body): array
    {
        $message = Json::firstText($body, ['/message', '/detail', '/data/message']);
        if ($message === null && is_array($body) && ($body === [] || ! array_is_list($body))) {
            $text = Json::encode(Json::map(self::sorted($body)));
            if (strlen($text) > 2) {
                $message = $text;
            }
        }

        return [Json::firstText($body, ['/code', '/error_code']), $message];
    }

    /** Inquire a payment through the transaction inquiry (a 404 means not paid yet). */
    public static function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $http = new HttpClient($config);
        $token = self::authToken($http, $config);
        $body = ['auth_token' => $token, 'merchant_order_id' => $payment->reference];
        $order = $payment->providerReference;
        if ($order !== null && preg_match('/^[0-9]*$/', $order) === 1) {
            $body['order_id'] = $order;
        }
        $response = $http->postJsonReadOnly(
            self::base($config).'/api/ecommerce/orders/transaction_inquiry',
            ['Authorization' => "Bearer {$token}"],
            $body,
        );
        if ($response->status === 404) {
            return new Inquiry(PaymentStatus::Pending, 'not_found', reference: $payment->reference, raw: $http->redact($response->body));
        }
        $response = $http->ensure($response, self::errorFields(...));

        return self::inquiryFromTransaction($http, $response->body, $payment);
    }

    private static function inquiryFromTransaction(HttpClient $http, mixed $obj, PaymentRef $payment): Inquiry
    {
        [$status, $rawStatus] = self::transactionStatus($obj);
        $amount = self::moneyOf($obj);
        $refunded = self::int($obj, '/refunded_amount_cents');

        return new Inquiry(
            $status,
            $rawStatus,
            reference: Json::firstText($obj, ['/order/merchant_order_id', '/merchant_order_id']) ?? $payment->reference,
            providerReference: Json::firstText($obj, ['/order/id', '/order']),
            transactionId: Json::text($obj, '/id'),
            amount: $amount,
            refunded: $refunded === null ? null : new Money($refunded, $amount !== null ? $amount->currency : Currency::egp()),
            method: self::methodOf($obj),
            raw: $http->redact($obj),
        );
    }

    /** Refund a transaction (the auth token in the body for the legacy API). */
    public static function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request, bool $authInBody): OperationResult
    {
        $http = new HttpClient($config);
        $transaction = $payment->requireTransactionId($config->name);
        $body = ['transaction_id' => $transaction, 'amount_cents' => $request->amount->minor];
        $headers = [];
        if ($authInBody) {
            $body['auth_token'] = self::authToken($http, $config);
        } else {
            $headers = self::tokenHeader($config);
        }
        $response = $http->ensure(
            $http->postJson(self::base($config).'/api/acceptance/void_refund/refund', $headers, $body),
            self::errorFields(...),
        );

        return self::operationResult($http, $response, $request->amount);
    }

    /** Void a same-day transaction (the auth token in the body for the legacy API). */
    public static function void(DriverConfig $config, PaymentRef $payment, bool $authInBody): OperationResult
    {
        $http = new HttpClient($config);
        $transaction = $payment->requireTransactionId($config->name);
        $body = ['transaction_id' => $transaction];
        $headers = [];
        if ($authInBody) {
            $body['auth_token'] = self::authToken($http, $config);
        } else {
            $headers = self::tokenHeader($config);
        }
        $response = $http->ensure(
            $http->postJson(self::base($config).'/api/acceptance/void_refund/void', $headers, $body),
            self::errorFields(...),
        );

        return self::operationResult($http, $response, $payment->amount);
    }

    private static function operationResult(HttpClient $http, HttpResponse $response, Money $amount): OperationResult
    {
        $body = $response->body;
        $status = match (true) {
            self::flag($body, '/success') => OperationStatus::Succeeded,
            self::flag($body, '/pending') => OperationStatus::Pending,
            default => OperationStatus::Failed,
        };

        return new OperationResult($status, Json::text($body, '/id'), $amount, $http->redact($body));
    }

    /** Verify a transaction callback's HMAC over the signed fields, then parse it (fails closed). */
    public static function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $received = $request->queryValue('hmac') ?? $request->headerValue('hmac') ?? throw EgypayException::missingSignature($config->name);
        $payload = $request->json($config->name);
        $kind = Json::text($payload, '/type') ?? 'TRANSACTION';
        if (! is_array($payload) || ! array_key_exists('obj', $payload)) {
            throw EgypayException::decode($config->name, 'the callback has no `obj`');
        }
        $obj = $payload['obj'];
        if (strcasecmp($kind, 'TOKEN') === 0) {
            $message = '';
            foreach (self::TOKEN_FIELDS as $key) {
                $message .= is_array($obj) && array_key_exists($key, $obj) ? Json::valueText($obj[$key]) : '';
            }
        } else {
            $message = self::transactionHmacString($obj);
        }
        if (! Signature::hexEq(self::hmac($config, $message), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        if (strcasecmp($kind, 'TRANSACTION') !== 0) {
            throw EgypayException::invalidRequest("Paymob `{$kind}` callbacks are not payment events");
        }
        [$status, $rawStatus] = self::transactionStatus($obj);
        $id = Json::text($obj, '/id') ?? '';
        $eventKind = match ($status) {
            PaymentStatus::Refunded, PaymentStatus::PartiallyRefunded => WebhookKind::Refund,
            PaymentStatus::Voided => WebhookKind::Void,
            default => WebhookKind::Payment,
        };
        $amount = self::moneyOf($obj);
        if ($eventKind === WebhookKind::Refund) {
            $refunded = self::int($obj, '/refunded_amount_cents');
            if ($refunded !== null && $refunded > 0) {
                $amount = new Money($refunded, $amount !== null ? $amount->currency : Currency::egp());
            }
        }

        // `merchant_order_id` is not in the signed string: only the signed `order.id` locates
        // the payment, so a valid signature can't be pointed at another payment.
        return new WebhookEvent(
            $config->name,
            $status,
            $rawStatus,
            "{$id}:{$status->value}",
            kind: $eventKind,
            reference: null,
            providerReference: Json::text($obj, '/order/id'),
            transactionId: $id,
            amount: $amount,
            method: self::methodOf($obj),
            raw: Redactor::value($payload, $config->secretValues()),
        );
    }

    /** Verify the HMAC of the browser return. */
    public static function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        $fields = $request->fields();
        $received = $fields['hmac'] ?? throw EgypayException::missingSignature($config->name);
        if (! Signature::hexEq(self::hmac($config, self::returnHmacString($fields)), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $reference = $fields['merchant_order_id'] ?? null;

        return new ReturnOutcome(
            $reference === '' ? null : $reference,
            $fields['order'] ?? $fields['order_id'] ?? null,
            true,
        );
    }

    /** The capabilities of either API (the legacy one offers cards, wallets and kiosks only). */
    public static function capabilities(bool $legacy): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void, Operation::Webhook, Operation::Return],
            $legacy
                ? ['card', 'wallet', 'kiosk']
                : ['card', 'wallet', 'kiosk', 'bnpl', 'bank_installments', 'apple_pay', 'meeza'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    private static function hmac(DriverConfig $config, string $message): string
    {
        return Signature::hmacSha512Hex($config->secret('hmac_secret'), $message);
    }

    /**
     * A boolean flag, read with the signer's rule (transactionHmacString): only JSON `true` is
     * true. A string "true" signs as `false`, so it must read as `false` too, or a signature over a
     * declined transaction would verify a body that claims success.
     */
    private static function flag(mixed $value, string $pointer): bool
    {
        return Json::at($value, $pointer) === true;
    }

    private static function int(mixed $value, string $pointer): ?int
    {
        $found = Json::at($value, $pointer);

        return match (true) {
            is_int($found) => $found,
            is_string($found) => self::parseInt($found),
            default => null,
        };
    }

    /** A signed 64-bit integer parsed strictly (an optional sign and digits only). */
    private static function parseInt(string $text): ?int
    {
        if (preg_match('/^([+-]?)0*(\d+)$/', $text, $match) !== 1) {
            return null;
        }
        $digits = $match[2];
        $limit = $match[1] === '-' ? '9223372036854775808' : (string) PHP_INT_MAX;
        if (strlen($digits) > strlen($limit) || strlen($digits) === strlen($limit) && strcmp($digits, $limit) > 0) {
            return null;
        }
        if ($match[1] === '-') {
            return $digits === '9223372036854775808' ? PHP_INT_MIN : -(int) $digits;
        }

        return (int) $digits;
    }

    private static function moneyOf(mixed $obj): ?Money
    {
        $minor = self::int($obj, '/amount_cents');
        if ($minor === null) {
            return null;
        }
        $currency = Currency::egp();
        $code = Json::text($obj, '/currency');
        if ($code !== null) {
            try {
                $currency = Currency::of($code);
            } catch (EgypayException) {
                $currency = Currency::egp();
            }
        }

        return new Money($minor, $currency);
    }

    private static function methodOf(mixed $obj): ?PaymentMethod
    {
        $kind = Json::text($obj, '/source_data/type');
        if ($kind === null) {
            return null;
        }
        $kind = strtolower($kind);
        $sub = strtolower(Json::text($obj, '/source_data/sub_type') ?? '');

        return match ($kind) {
            'card' => PaymentMethod::card(),
            'wallet' => PaymentMethod::wallet(str_contains($sub, 'vodafone') ? 'vodafone_cash' : 'any'),
            'aggregator', 'cash_collection', 'kiosk' => PaymentMethod::kiosk('any'),
            'valu' => PaymentMethod::valu(),
            'apple_pay', 'applepay' => PaymentMethod::applePay(),
            default => PaymentMethod::other($kind),
        };
    }

    /**
     * Object keys sorted recursively, as the reference serializes JSON objects.
     *
     * @param  array<array-key, mixed>  $value
     * @return array<array-key, mixed>
     */
    private static function sorted(array $value): array
    {
        if (! array_is_list($value)) {
            ksort($value, SORT_STRING);
        }
        foreach ($value as $key => $item) {
            if (is_array($item)) {
                $value[$key] = $item === [] ? $item : self::sorted($item);
            }
        }

        return $value;
    }
}
