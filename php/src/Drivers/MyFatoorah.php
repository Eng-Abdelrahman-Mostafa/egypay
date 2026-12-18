<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\AbstractGateway;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\ConfigKeys;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\ProviderMethod;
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
use Illuminate\Support\Facades\Log;
use stdClass;
use Throwable;

/**
 * MyFatoorah: the hosted payment page (`POST /v3/payments`), invoice inquiry
 * (`GET /v3/invoices/…`), refunds (`POST /v3/refunds`), the methods and service charges
 * `InitiatePayment` lists for an amount, and version 2 webhooks signed with `MyFatoorah-Signature`.
 *
 * Credentials: `api_key` (the `Authorization: Bearer` token) and `webhook_secret` (the webhook v2
 * signing secret). Options: `country` (the live host, `EGY` by default; every country tests on
 * `apitest.myfatoorah.com`) and `base_url`.
 *
 * The webhook signature does not cover the amount, so a verified webhook only says which invoice
 * to ask about: the payment settles from the invoice inquiry. A refund is a request MyFatoorah
 * reviews: it starts `pending`.
 */
final class MyFatoorah extends AbstractGateway
{
    /** The webhook signature header. */
    public const SIGNATURE_HEADER = 'myfatoorah-signature';

    /** The webhook version header (only `v2` is accepted). */
    public const VERSION_HEADER = 'myfatoorah-webhook-version';

    /** The test host every country shares. */
    public const TEST_HOST = 'https://apitest.myfatoorah.com';

    /** The signed fields of a version 2 webhook, in MyFatoorah's order, per event code. */
    private const SIGNED_FIELDS = [
        1 => ['Invoice.Id', 'Invoice.Status', 'Transaction.Status', 'Transaction.PaymentId', 'Invoice.ExternalIdentifier'],
        2 => ['Refund.Id', 'Refund.Status', 'Amount.ValueInBaseCurrency', 'ReferencedInvoice.Id'],
        3 => ['Deposit.Reference', 'Deposit.ValueInBaseCurrency', 'Deposit.NumberOfTransactions'],
        4 => ['Supplier.Code', 'KycDecision.Status'],
        5 => ['Recurring.Id', 'Recurring.Status', 'Recurring.InitialInvoiceId'],
    ];

    public function name(): string
    {
        return 'myfatoorah';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(['api_key', 'webhook_secret'], ['country', 'base_url'], ['api_key', 'webhook_secret']);
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Webhook],
            ['card', 'apple_pay'],
            signatureCoversOutcome: false,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /** The live API host for a country (ISO 3166 alpha-3), or `config` for one MyFatoorah doesn't serve. */
    public static function liveHost(string $country): string
    {
        $country = strtoupper($country);

        return match ($country) {
            'EGY' => 'https://api-eg.myfatoorah.com',
            'KWT', 'BHR', 'OMN', 'JOR' => 'https://api.myfatoorah.com',
            'SAU' => 'https://api-sa.myfatoorah.com',
            'ARE' => 'https://api-ae.myfatoorah.com',
            'QAT' => 'https://api-qa.myfatoorah.com',
            default => throw EgypayException::config("MyFatoorah has no API host for country `{$country}` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)"),
        };
    }

    /**
     * The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order,
     * `Name=value` joined with `,` (a missing or null value is empty); null for an event code
     * MyFatoorah doesn't document.
     */
    public static function webhookSignatureString(int $code, mixed $data): ?string
    {
        $fields = self::SIGNED_FIELDS[$code] ?? null;
        if ($fields === null) {
            return null;
        }
        $parts = [];
        foreach ($fields as $name) {
            $value = self::field($data, $name);
            $parts[] = $name.'='.($value === null ? '' : self::phpText($value[0]));
        }

        return implode(',', $parts);
    }

    /** The `MyFatoorah-Signature` of a version 2 webhook: `base64(HMAC_SHA256(secret, string))`. */
    public static function webhookSignature(string $secret, int $code, mixed $data): ?string
    {
        $string = self::webhookSignatureString($code, $data);

        return $string === null ? null : Signature::hmacSha256Base64($secret, $string);
    }

    /**
     * The inquiry an invoice (`GET /v3/invoices/…`) answers, after checking it is this payment's;
     * `decode` when the invoice is another payment's or has no status.
     */
    public static function invoiceInquiry(string $driver, mixed $body, PaymentRef $payment): Inquiry
    {
        $data = Json::at($body, '/Data');
        $invoice = Json::at($data, '/Invoice');
        $id = Json::text($invoice, '/Id') ?? throw EgypayException::decode($driver, 'the invoice has no Id');
        // The answer must be about this payment: the stored invoice id, and the reference sent as
        // the external identifier.
        if ($payment->providerReference !== null && $payment->providerReference !== $id) {
            throw EgypayException::decode($driver, "asked for invoice {$payment->providerReference}, MyFatoorah answered {$id}");
        }
        $external = Json::text($invoice, '/ExternalIdentifier');
        if ($external !== null && $external !== $payment->reference) {
            throw EgypayException::decode($driver, "the invoice belongs to `{$external}`, not `{$payment->reference}`");
        }
        $rawStatus = strtoupper(Json::text($invoice, '/Status') ?? throw EgypayException::decode($driver, 'the invoice has no Status'));
        $transactions = Json::at($data, '/Transactions');
        $transactions = Json::isList($transactions) ? $transactions : [];
        $withStatus = function (string $wanted) use ($transactions): mixed {
            foreach ($transactions as $transaction) {
                $status = Json::text($transaction, '/Status');
                if ($status !== null && strcasecmp($status, $wanted) === 0) {
                    return $transaction;
                }
            }

            return null;
        };
        $success = $withStatus('SUCCESS');
        $authorized = $withStatus('AUTHORIZE');
        $last = $transactions === [] ? null : $transactions[count($transactions) - 1];
        $lastStatus = $last === null ? null : Json::text($last, '/Status');
        // Paid only with a successful transaction, as MyFatoorah's own library decides.
        if ($rawStatus === 'PAID' && $success !== null) {
            [$status, $transaction] = [PaymentStatus::Paid, $success];
        } elseif ($authorized !== null && $rawStatus !== 'CANCELED') {
            [$status, $transaction] = [PaymentStatus::Authorized, $authorized];
        } elseif (in_array($rawStatus, ['CANCELED', 'CANCELLED', 'EXPIRED'], true)) {
            [$status, $transaction] = [PaymentStatus::Expired, $last];
        } elseif ($lastStatus !== null && strcasecmp($lastStatus, 'FAILED') === 0) {
            [$status, $transaction] = [PaymentStatus::Failed, $last];
        } else {
            [$status, $transaction] = [PaymentStatus::Pending, $last];
        }
        $methodName = $transaction === null ? null : Json::text($transaction, '/PaymentMethod');
        $amount = Json::at($data, '/Amount');
        $money = function (string $value, string $currencyPointer) use ($amount): ?Money {
            $code = Json::text($amount, $currencyPointer);
            if ($code === null || ! is_array($amount) || ! array_key_exists($value, $amount)) {
                return null;
            }
            try {
                return Money::fromJsonMajor($amount[$value], Currency::of($code));
            } catch (EgypayException) {
                return null;
            }
        };
        // The order was created in the payment's currency (`DisplayCurrency`); the base currency
        // only answers when it is the same one.
        $display = $money('ValueInDisplayCurrency', '/DisplayCurrency');
        if ($display !== null && ! $display->currency->equals($payment->amount->currency)) {
            $display = null;
        }

        return new Inquiry(
            $status,
            $rawStatus,
            reference: $payment->reference,
            providerReference: $id,
            transactionId: $transaction === null ? null : Json::text($transaction, '/PaymentId'),
            amount: $display ?? $money('ValueInBaseCurrency', '/BaseCurrency'),
            method: $methodName === null ? null : self::methodOfName($methodName),
            raw: Redactor::value($body, []),
        );
    }

    /** The refunded total a `GetRefundStatus` answer reports: refunds in the `Refunded` state, in the base currency. */
    public static function refundedTotal(mixed $body): ?Money
    {
        $results = Json::at($body, '/Data/RefundStatusResult');
        if (! Json::isList($results)) {
            return null;
        }
        $total = null;
        foreach ($results as $refund) {
            $status = Json::text($refund, '/RefundStatus');
            if ($status === null || strcasecmp($status, 'Refunded') !== 0) {
                continue;
            }
            $code = Json::text($refund, '/BaseCurrency');
            if ($code === null) {
                return null;
            }
            if (is_array($refund) && array_key_exists('RefundAmount', $refund)) {
                $value = $refund['RefundAmount'];
            } elseif (is_array($refund) && array_key_exists('Amount', $refund)) {
                $value = $refund['Amount'];
            } else {
                return null;
            }
            try {
                $money = Money::fromJsonMajor($value, Currency::of($code));
            } catch (EgypayException) {
                return null;
            }
            if ($total === null) {
                $total = $money;
            } elseif ($total->currency->equals($money->currency)) {
                $total = new Money(self::saturatingAdd($total->minor, $money->minor), $total->currency);
            } else {
                return null;
            }
        }

        return $total;
    }

    /**
     * The methods an `InitiatePayment` answer lists, with their service charges.
     *
     * @return list<ProviderMethod>
     */
    public static function listedMethods(mixed $body, Money $amount): array
    {
        $methods = Json::at($body, '/Data/PaymentMethods');
        $listed = [];
        foreach (Json::isList($methods) ? $methods : [] as $entry) {
            $code = Json::text($entry, '/PaymentMethodCode');
            if ($code === null) {
                continue;
            }
            $method = self::methodOfCode($code);
            if ($method === null) {
                continue;
            }
            foreach ($listed as $known) {
                if ($known->method->equals($method)) {
                    continue 2;
                }
            }
            $currency = $amount->currency;
            $iso = Json::text($entry, '/CurrencyIso');
            if ($iso !== null) {
                try {
                    $currency = Currency::of($iso);
                } catch (EgypayException) {
                    $currency = $amount->currency;
                }
            }
            $charge = self::majorMember($entry, 'ServiceCharge', $currency) ?? new Money(0, $currency);
            $total = self::majorMember($entry, 'TotalAmount', $currency) ?? new Money(self::saturatingAdd($amount->minor, $charge->minor), $currency);
            $listed[] = new ProviderMethod(
                $method,
                $code,
                Json::firstText($entry, ['/PaymentMethodEn', '/PaymentMethodAr']) ?? '',
                $charge,
                $total,
                Json::text($entry, '/ImageUrl'),
            );
        }

        return $listed;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::bearer($config);
        $customer = $request->customer;
        $name = trim($customer->firstName.' '.$customer->lastName);
        $customerJson = ['Reference' => $request->reference];
        if ($name !== '') {
            $customerJson['Name'] = $name;
        }
        if ($customer->email !== '') {
            $customerJson['Email'] = $customer->email;
        }
        $urls = [];
        if ($request->returnUrl !== null) {
            $urls['Redirection'] = self::withReference($request->returnUrl, $request->reference);
        }
        if ($request->webhookUrl !== null) {
            $urls['Webhook'] = $request->webhookUrl;
        }
        $body = [
            'Order' => [
                'Amount' => self::number($request->amount),
                'Currency' => $request->amount->currency->code,
                'ExternalIdentifier' => $request->reference,
            ],
            'Customer' => $customerJson,
            'IntegrationUrls' => Json::map($urls),
            'Language' => strtoupper($request->language->value),
        ];
        $primary = $request->primaryMethod();
        $method = $primary === null ? null : self::v3Method($primary);
        if ($method !== null) {
            $body['PaymentMethod'] = $method;
        }
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(self::base($config).'/v3/payments', $headers, $body));
        $data = Json::at($response->body, '/Data');
        $invoice = Json::text($data, '/InvoiceId') ?? throw EgypayException::decode($config->name, 'the payment has no InvoiceId');
        $url = Json::text($data, '/PaymentURL') ?? throw EgypayException::decode($config->name, 'the payment has no PaymentURL');

        return new Checkout(
            $config->name,
            $request->reference,
            $invoice,
            // Even a payment MyFatoorah reports complete settles only from the inquiry.
            PaymentStatus::Pending,
            CheckoutAction::redirect($url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $base = self::base($config);
        $url = $payment->providerReference !== null
            ? "{$base}/v3/invoices/".Signature::rfc3986($payment->providerReference)
            // The create call's answer was lost: find the invoice by its external identifier.
            : "{$base}/v3/invoices/externalIdentifier/".Signature::rfc3986($payment->reference);
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->get($url, self::bearer($config)));
        $inquiry = self::invoiceInquiry($config->name, $response->body, $payment);
        if (in_array($inquiry->status, [PaymentStatus::Paid, PaymentStatus::Authorized], true) && $inquiry->providerReference !== null) {
            // Refunds made since (by egypay or in the portal), as MyFatoorah reports them.
            try {
                $inquiry->refunded = self::refundStatus($config, $inquiry->providerReference);
            } catch (EgypayException $error) {
                self::warn($payment->reference, $error);
            }
        }

        return $inquiry;
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $paymentId = $payment->requireTransactionId($config->name);
        $body = [
            'PaymentId' => $paymentId,
            'Amount' => self::number($request->amount),
            'ExternalIdentifier' => $request->refundReference,
        ];
        if ($request->reason !== null) {
            $body['Comment'] = $request->reason;
        }
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(self::base($config).'/v3/refunds', self::bearer($config), $body));
        $refund = Json::at($response->body, '/Data/Refund');
        // A refund is a request MyFatoorah reviews: it starts pending.
        $status = match (strtoupper(Json::text($refund, '/Status') ?? '')) {
            'REFUNDED' => OperationStatus::Succeeded,
            'CANCELED', 'CANCELLED', 'REJECTED' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };

        return new OperationResult($status, Json::text($refund, '/Id'), $request->amount, $http->redact($response->body));
    }

    public function providerMethods(DriverConfig $config, Money $amount): array
    {
        $http = new HttpClient($config);
        $body = ['InvoiceAmount' => self::number($amount), 'CurrencyIso' => $amount->currency->code];
        $response = self::ensureOk($http, $http->postJsonReadOnly(self::base($config).'/v2/InitiatePayment', self::bearer($config), $body));

        return self::listedMethods($response->body, $amount);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $received = $request->headerValue(self::SIGNATURE_HEADER) ?? throw EgypayException::missingSignature($config->name);
        $secret = $config->secret('webhook_secret');
        $version = $request->headerValue(self::VERSION_HEADER);
        if ($version === null || strcasecmp(trim($version), 'v2') !== 0) {
            // Version 1 signs a different string; this driver verifies version 2 only.
            throw EgypayException::missingSignature($config->name);
        }
        $payload = $request->json($config->name);
        $code = Json::at($payload, '/Event/Code');
        if (is_string($code)) {
            $code = self::parseInteger($code);
        }
        if (! is_int($code)) {
            throw EgypayException::missingSignature($config->name);
        }
        $objects = Json::decodeObjects($request->body);
        if (! $objects instanceof stdClass || ! (($objects->Data ?? null) instanceof stdClass)) {
            throw EgypayException::missingSignature($config->name);
        }
        $data = $payload['Data'];
        $expected = self::webhookSignature($secret, $code, $data) ?? throw EgypayException::missingSignature($config->name);
        if (! Signature::exactEq($expected, $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $signed = function (string $path) use ($data): ?string {
            $value = self::field($data, $path);
            $text = $value === null ? '' : self::phpText($value[0]);

            return $text === '' ? null : $text;
        };
        if ($code === 1) {
            $rawStatus = strtoupper($signed('Transaction.Status') ?? '');
            $status = match ($rawStatus) {
                'SUCCESS' => PaymentStatus::Paid,
                'AUTHORIZE' => PaymentStatus::Authorized,
                'FAILED' => PaymentStatus::Failed,
                'CANCELED', 'CANCELLED' => PaymentStatus::Expired,
                default => PaymentStatus::Pending,
            };
            $invoice = $signed('Invoice.Id');
            $paymentId = $signed('Transaction.PaymentId');
            // Only the signed invoice id locates the payment; the status is a hint the invoice
            // inquiry confirms.
            $event = new WebhookEvent(
                $config->name,
                $status,
                $rawStatus,
                ($invoice ?? '').':'.($paymentId ?? '').":{$rawStatus}",
                providerReference: $invoice,
                transactionId: $paymentId,
            );
        } elseif ($code === 2) {
            $rawStatus = strtoupper($signed('Refund.Status') ?? '');
            $event = new WebhookEvent(
                $config->name,
                $rawStatus === 'REFUNDED' ? PaymentStatus::Refunded : PaymentStatus::Paid,
                "refund:{$rawStatus}",
                'refund:'.($signed('Refund.Id') ?? '').":{$rawStatus}",
                kind: WebhookKind::Refund,
                providerReference: $signed('ReferencedInvoice.Id'),
            );
        } else {
            // Deposits, supplier KYC and recurring events are verified, then ignored: they locate
            // no payment.
            $event = new WebhookEvent($config->name, PaymentStatus::Pending, "event:{$code}", "event:{$code}:{$expected}");
        }
        $event->raw = Redactor::value($payload, $config->secretValues());

        return $event;
    }

    private static function refundStatus(DriverConfig $config, string $invoice): ?Money
    {
        $http = new HttpClient($config);
        $response = $http->postJsonReadOnly(self::base($config).'/v2/GetRefundStatus', self::bearer($config), ['Key' => $invoice, 'KeyType' => 'InvoiceId']);
        // An invoice with no refunds may answer with a refusal: that is no refund.
        try {
            $response = self::ensureOk($http, $response);
        } catch (EgypayException) {
            return null;
        }

        return self::refundedTotal($response->body);
    }

    private static function warn(string $reference, EgypayException $error): void
    {
        try {
            Log::warning('egypay myfatoorah refund status failed', ['reference' => $reference, 'error' => $error->getMessage()]);
        } catch (Throwable) {
            // No logger outside a Laravel application.
        }
    }

    private static function base(DriverConfig $config): string
    {
        $url = $config->get('base_url');
        if ($url !== null) {
            return rtrim($url, '/');
        }
        if ($config->mode !== Mode::Live) {
            return self::TEST_HOST;
        }

        return self::liveHost($config->get('country') ?? 'EGY');
    }

    /** @return array<string, string> */
    private static function bearer(DriverConfig $config): array
    {
        return ['Authorization' => 'Bearer '.$config->secret('api_key')];
    }

    /** The response if it is 2xx and `IsSuccess` isn't false (MyFatoorah's own success test). */
    private static function ensureOk(HttpClient $http, HttpResponse $response): HttpResponse
    {
        $response = $http->ensure($response, self::errorFields(...));
        $flag = is_array($response->body) && array_key_exists('IsSuccess', $response->body) ? $response->body['IsSuccess'] : null;
        $refused = match (true) {
            is_bool($flag) => ! $flag,
            is_string($flag) => strcasecmp($flag, 'true') !== 0,
            default => false,
        };
        if ($refused) {
            throw $http->providerError($response, self::errorFields(...));
        }

        return $response;
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        $errors = null;
        if (is_array($body) && array_key_exists('ValidationErrors', $body)) {
            $errors = $body['ValidationErrors'];
        } elseif (is_array($body) && array_key_exists('FieldsErrors', $body)) {
            $errors = $body['FieldsErrors'];
        }
        $message = null;
        if (Json::isList($errors)) {
            $message = implode('; ', array_map(fn ($error) => (Json::text($error, '/Name') ?? '').': '.(Json::text($error, '/Error') ?? ''), $errors));
            if ($message === '') {
                $message = null;
            }
        }

        return [
            Json::firstText($body, ['/Data/ErrorCode', '/ErrorCode']),
            $message ?? Json::firstText($body, ['/Data/ErrorMessage', '/Message']),
        ];
    }

    /** A decimal amount as a JSON number (`100.0`, or `100` for a currency without decimals). */
    private static function number(Money $money): int|float
    {
        $text = $money->toDecimal();

        return str_contains($text, '.') ? (float) $text : (int) $text;
    }

    /** The `PaymentMethod` value `POST /v3/payments` takes; null shows every enabled method. */
    private static function v3Method(PaymentMethod $method): ?string
    {
        return match ($method->type) {
            'card' => 'CARD',
            'apple_pay' => 'APPLE_PAY',
            'other' => strtoupper((string) $method->detail),
            default => null,
        };
    }

    /** The method an `InitiatePayment` code selects, when `POST /v3/payments` can target it. */
    private static function methodOfCode(string $code): ?PaymentMethod
    {
        return match (strtolower($code)) {
            'vm' => PaymentMethod::card(),
            'ap' => PaymentMethod::applePay(),
            'gp' => PaymentMethod::other('GOOGLE_PAY'),
            'kn' => PaymentMethod::other('KNET'),
            default => null,
        };
    }

    private static function methodOfName(string $name): PaymentMethod
    {
        $upper = str_replace([' ', '_'], '', strtoupper($name));
        if (str_contains($upper, 'VISA') || str_contains($upper, 'MASTER') || $upper === 'CARD') {
            return PaymentMethod::card();
        }
        if (str_contains($upper, 'APPLEPAY')) {
            return PaymentMethod::applePay();
        }

        return PaymentMethod::other(strtolower($name));
    }

    private static function withReference(string $url, string $reference): string
    {
        $separator = str_contains($url, '?') ? '&' : '?';

        return "{$url}{$separator}reference={$reference}";
    }

    /** A member in major units, or null when missing or not an amount. */
    private static function majorMember(mixed $entry, string $key, Currency $currency): ?Money
    {
        if (! is_array($entry) || ! array_key_exists($key, $entry)) {
            return null;
        }
        try {
            return Money::fromJsonMajor($entry[$key], $currency);
        } catch (EgypayException) {
            return null;
        }
    }

    /** A decimal integer within the i64 range (an optional sign, no spaces), or null. */
    private static function parseInteger(string $text): ?int
    {
        if (preg_match('/\A([+-]?)0*(\d+)\z/', $text, $match) !== 1) {
            return null;
        }
        $limit = $match[1] === '-' ? '9223372036854775808' : '9223372036854775807';
        if (strlen($match[2]) > 19 || (strlen($match[2]) === 19 && strcmp($match[2], $limit) > 0)) {
            return null;
        }
        if ($match[1] === '-') {
            return $match[2] === '9223372036854775808' ? PHP_INT_MIN : -(int) $match[2];
        }

        return (int) $match[2];
    }

    private static function saturatingAdd(int $a, int $b): int
    {
        if ($b > 0 && $a > PHP_INT_MAX - $b) {
            return PHP_INT_MAX;
        }
        if ($b < 0 && $a < PHP_INT_MIN - $b) {
            return PHP_INT_MIN;
        }

        return $a + $b;
    }

    /**
     * The value at a dotted path of objects, wrapped so a JSON null is told apart from a missing
     * member.
     *
     * @return array{0: mixed}|null
     */
    private static function field(mixed $data, string $path): ?array
    {
        foreach (explode('.', $path) as $key) {
            if (! is_array($data) || array_is_list($data) && $data !== [] || ! array_key_exists($key, $data)) {
                return null;
            }
            $data = $data[$key];
        }

        return [$data];
    }

    /**
     * A JSON value as PHP's `sprintf('%s', …)` writes it into the signed string: null and false
     * are empty, true is `1`, whole floats have no fraction.
     */
    private static function phpText(mixed $value): string
    {
        return match (true) {
            $value === null, $value === false => '',
            $value === true => '1',
            is_string($value) => $value,
            is_int($value) => (string) $value,
            is_float($value) => floor($value) === $value && abs($value) < 1e15
                ? (string) (int) $value
                : str_replace(['.0e', 'e+'], ['e', 'e'], Json::number($value)),
            default => Json::encode($value),
        };
    }
}
