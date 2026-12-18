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
use Egypay\Gateway\CardToken;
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
 * Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the
 * orders API, `x-kashier-signature` webhooks, signed redirects, and saved cards.
 *
 * Credentials: `secret_key` (the `Authorization` header), `api_key` (the "Payment API key": the
 * `api-key` header and the key of every Kashier signature). Options: `merchant_id`, `base_url`,
 * `fep_url`, `save_card_mode` (`forced` or `optional`), `token_interaction_source` (`MOTO`).
 *
 * The transaction id this driver reports is `"{kashierOrderId}:{transactionId}"`, or just the
 * order id when Kashier gives no transaction id; a refund or void then targets the order's pay
 * transaction. A saved card is read from Kashier's transaction record once an inquiry finds the
 * payment paid, and kept only if the customer's saved-card list holds it.
 */
final class Kashier extends AbstractGateway
{
    /** The webhook signature header. */
    public const SIGNATURE_HEADER = 'x-kashier-signature';

    /** The redirect parameters Kashier signs, in order. */
    public const REDIRECT_FIELDS = [
        'paymentStatus', 'cardDataToken', 'maskedCard', 'merchantOrderId', 'orderId',
        'cardBrand', 'orderReference', 'transactionId', 'amount', 'currency',
    ];

    /** The webhook fields that must be signed: everything used to locate and settle the payment. */
    public const SIGNED_WEBHOOK_KEYS = ['amount', 'currency', 'kashierOrderId', 'merchantOrderId', 'status'];

    public function name(): string
    {
        return 'kashier';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secret_key', 'api_key'],
            ['merchant_id', 'base_url', 'fep_url', 'save_card_mode', 'token_interaction_source'],
            ['secret_key', 'api_key', 'merchant_id'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [
                Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void,
                Operation::Webhook, Operation::Return, Operation::ChargeSavedCard,
            ],
            ['card', 'wallet', 'bank_installments', 'bnpl', 'apple_pay', 'meeza', 'instapay'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    /**
     * The order hash Kashier's hosted page and Direct API check:
     * `hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))`, with
     * `.{customer_reference}` appended when the payment saves or uses a card token.
     */
    public static function orderHash(string $apiKey, string $merchantId, string $order, string $amount, string $currency, ?string $customerReference = null): string
    {
        $path = "/?payment={$merchantId}.{$order}.{$amount}.{$currency}";
        if ($customerReference !== null) {
            $path .= '.'.$customerReference;
        }

        return Signature::hmacSha256Hex($apiKey, $path);
    }

    /** The `Kashier-Hash` of the saved-card API: `hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer}"))`. */
    public static function tokenizationHash(string $apiKey, string $merchantId, string $customerReference): string
    {
        return Signature::hmacSha256Hex($apiKey, "/?tokenization={$merchantId}.{$customerReference}");
    }

    /** Whether a value is a Kashier order id (a UUID) rather than a payment session id. */
    public static function isOrderId(string $value): bool
    {
        $parts = explode('-', $value);
        if (count($parts) !== 5) {
            return false;
        }
        foreach ([8, 4, 4, 4, 12] as $index => $length) {
            if (strlen($parts[$index]) !== $length || ! ctype_xdigit($parts[$index])) {
                return false;
            }
        }

        return true;
    }

    /** The string a webhook is signed over: `signatureKeys` sorted, `key=rfc3986(value)` joined with `&`. */
    public static function webhookSignatureString(mixed $data): string
    {
        $keys = array_values(array_filter(self::signatureKeys($data), 'is_string'));
        sort($keys, SORT_STRING);
        $pairs = [];
        foreach ($keys as $key) {
            $value = is_array($data) && array_key_exists($key, $data) ? self::signedText($data[$key]) : '';
            $pairs[] = $key.'='.Signature::rfc3986($value);
        }

        return implode('&', $pairs);
    }

    /** Normalise a Kashier session or transaction status. */
    public static function statusOf(string $raw): PaymentStatus
    {
        return match (strtoupper($raw)) {
            'PAID', 'SUCCESS', 'SUCCESSFUL', 'CAPTURED' => PaymentStatus::Paid,
            'AUTHORIZED' => PaymentStatus::Authorized,
            'REFUNDED' => PaymentStatus::Refunded,
            'PARTIALLY_REFUNDED' => PaymentStatus::PartiallyRefunded,
            'VOIDED', 'REVERSED' => PaymentStatus::Voided,
            'FAILED', 'FAILURE', 'REJECTED' => PaymentStatus::Failed,
            'EXPIRED', 'ABANDONED' => PaymentStatus::Expired,
            'CANCELLED', 'CANCELED' => PaymentStatus::Cancelled,
            default => PaymentStatus::Pending,
        };
    }

    /**
     * The outcome of a refund, void or capture answer: `response.result` when present, else the
     * transaction outcome in `response.status`, else the top-level `status`.
     */
    public static function operationStatus(mixed $body): OperationStatus
    {
        $of = fn (string $value): ?OperationStatus => match (strtoupper($value)) {
            'SUCCESS' => OperationStatus::Succeeded,
            'PENDING', 'REFUND_PENDING', 'INITIATED' => OperationStatus::Pending,
            'FAILURE', 'FAILED', 'DECLINED', 'ERROR', 'REJECTED' => OperationStatus::Failed,
            default => null,
        };
        $result = Json::text($body, '/response/result');
        if ($result !== null) {
            return $of($result) ?? OperationStatus::Failed;
        }
        $status = Json::text($body, '/response/status');
        $outcome = $status === null ? null : $of($status);
        if ($outcome !== null) {
            return $outcome;
        }
        $status = Json::text($body, '/status');

        return ($status === null ? null : $of($status)) ?? OperationStatus::Failed;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::headers($config);
        $merchantId = $config->require('merchant_id');
        $returnUrl = $request->returnUrl ?? throw EgypayException::invalidRequest('Kashier needs a return URL (merchantRedirect)');
        $seconds = $request->expiresIn ?? 3600;
        $expireAt = self::timestamp(Carbon::now()->addSeconds($seconds));
        $metadata = $request->metadata;
        $metadata['reference'] = $request->reference;
        $body = [
            'expireAt' => $expireAt,
            'maxFailureAttempts' => 3,
            'paymentType' => 'credit',
            'amount' => $request->amount->toDecimal(),
            'currency' => $request->amount->currency->code,
            'order' => $request->reference,
            'merchantId' => $merchantId,
            'merchantRedirect' => $returnUrl,
            'type' => 'one-time',
            'display' => $request->language->value,
            'interactionSource' => 'ECOMMERCE',
            'customer' => [
                'email' => $request->customer->email,
                'reference' => $request->customer->id ?? $request->reference,
            ],
            'metaData' => $metadata,
        ];
        if ($request->webhookUrl !== null) {
            $body['serverWebhook'] = $request->webhookUrl;
        }
        $methods = self::allowedMethods($request->methods);
        if ($methods !== null) {
            $body['allowedMethods'] = $methods;
        }
        if ($request->description !== null) {
            $body['description'] = mb_substr($request->description, 0, 119);
        }
        if (self::wantsSavedCard($request)) {
            // Kashier saves the card under the customer reference: the customer's own id, the
            // same one a later charge sends.
            $body['customer']['reference'] = self::customerReference($request);
            $mode = $config->get('save_card_mode') ?? 'forced';
            if (! in_array($mode, ['forced', 'optional'], true)) {
                throw EgypayException::config("Kashier option save_card_mode must be `forced` or `optional`, not `{$mode}`");
            }
            $body['saveCard'] = $mode;
        }
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::api($config).'/v3/payment/sessions', $headers, $body), self::errorFields(...));
        $session = Json::firstText($response->body, ['/_id', '/data/_id', '/id'])
            ?? throw EgypayException::decode($config->name, 'the session has no _id');
        $url = Json::firstText($response->body, ['/sessionUrl', '/data/sessionUrl'])
            ?? throw EgypayException::decode($config->name, 'the session has no sessionUrl');

        return new Checkout(
            $config->name,
            $request->reference,
            $session,
            PaymentStatus::Pending,
            CheckoutAction::hostedSession($session, $url),
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $session = $payment->providerReference;
        $inquiry = $session !== null && ! self::isOrderId($session)
            ? self::inquireSession($config, $payment, $session)
            // A saved-card charge (or a charge whose answer was lost): no session to ask.
            : self::inquireTransaction($config, $payment);
        if (in_array($inquiry->status, [PaymentStatus::Paid, PaymentStatus::Authorized], true) && $payment->saveCardFor !== null) {
            try {
                $inquiry->card = self::savedCard($config, $payment, $payment->saveCardFor);
            } catch (EgypayException $error) {
                // The payment stands; only the saved card is unknown.
                if (function_exists('logger') && function_exists('app') && app()->bound('log')) {
                    logger()->warning('egypay kashier saved card lookup failed', ['reference' => $payment->reference, 'error' => $error->getMessage()]);
                }
            }
        }

        return $inquiry;
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        $apiKey = $config->secret('api_key');
        $merchantId = $config->require('merchant_id');
        $customer = self::customerReference($request);
        if ($token === '') {
            throw EgypayException::invalidRequest('an empty Kashier card token');
        }
        $amount = $request->amount->toDecimal();
        $currency = $request->amount->currency->code;
        $hash = self::orderHash($apiKey, $merchantId, $request->reference, $amount, $currency, $customer);
        $source = $config->get('token_interaction_source') ?? 'MOTO';
        $reconciliation = [];
        if ($request->webhookUrl !== null) {
            $reconciliation['webhookUrl'] = $request->webhookUrl;
        }
        if ($request->returnUrl !== null) {
            $reconciliation['merchantRedirect'] = $request->returnUrl;
            $reconciliation['redirect'] = true;
        }
        $metadata = $request->metadata;
        $metadata['reference'] = $request->reference;
        $order = ['reference' => $request->reference, 'amount' => $amount, 'currency' => $currency];
        if ($request->description !== null) {
            $order['description'] = mb_substr($request->description, 0, 119);
        }
        $body = [
            'apiOperation' => 'PAY',
            'paymentMethod' => [
                'type' => 'CARD',
                'card' => [
                    'cardToken' => $token,
                    'enable3DS' => ($request->options['enable_3ds'] ?? null) === true,
                ],
            ],
            'order' => $order,
            'customer' => ['reference' => $customer],
            'interactionSource' => $source,
            'reconciliation' => Json::map($reconciliation),
            'metaData' => $metadata,
            'merchantId' => $merchantId,
            'timestamp' => (string) Carbon::now()->getTimestampMs(),
        ];
        $http = new HttpClient($config);
        $response = $http->ensure($http->postJson(self::fep($config).'/v3/orders', ['Kashier-Hash' => $hash], $body), self::errorFields(...));

        return self::tokenChargeCheckout($config, $request, $http, $body, $response->body);
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $decimal = $request->amount->toDecimal();
        $amount = str_contains($decimal, '.') ? (float) $decimal : (int) $decimal;

        return $this->operate($config, $payment, [
            'apiOperation' => 'REFUND',
            'reason' => $request->reason ?? 'Refund',
            'transaction' => ['amount' => $amount],
        ], $request->amount);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        return $this->operate($config, $payment, ['apiOperation' => 'VOID', 'transaction' => []], $payment->amount);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $apiKey = $config->secret('api_key');
        $received = $request->headerValue(self::SIGNATURE_HEADER) ?? throw EgypayException::missingSignature($config->name);
        $payload = $request->json($config->name);
        if (! is_array($payload) || array_is_list($payload) && $payload !== [] || ! array_key_exists('data', $payload)) {
            throw EgypayException::decode($config->name, 'the webhook has no `data`');
        }
        $data = $payload['data'];
        $signed = self::signatureKeys($data);
        if ($signed === []) {
            // Without the signed key list nothing can be verified: fail closed.
            throw EgypayException::missingSignature($config->name);
        }
        $expected = Signature::hmacSha256Hex($apiKey, self::webhookSignatureString($data));
        if (! Signature::hexEq($expected, $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        // Everything used to locate or settle the payment must be signed.
        foreach (self::SIGNED_WEBHOOK_KEYS as $key) {
            if (! in_array($key, $signed, true)) {
                throw EgypayException::missingSignature($config->name);
            }
        }
        $eventName = strtolower(Json::text($payload, '/event') ?? 'pay');
        $outcome = strtoupper(Json::text($data, '/status') ?? '');
        [$kind, $status] = match (true) {
            $eventName === 'refund' && $outcome === 'SUCCESS' => [WebhookKind::Refund, PaymentStatus::Refunded],
            $eventName === 'partial_refund' && $outcome === 'SUCCESS' => [WebhookKind::Refund, PaymentStatus::PartiallyRefunded],
            in_array($eventName, ['void', 'reversal'], true) && $outcome === 'SUCCESS' => [WebhookKind::Void, PaymentStatus::Voided],
            // A failed or pending refund/void leaves the payment as it was.
            in_array($eventName, ['refund', 'partial_refund'], true) => [WebhookKind::Refund, PaymentStatus::Paid],
            in_array($eventName, ['void', 'reversal'], true) => [WebhookKind::Void, PaymentStatus::Paid],
            // A successful `reject` turns the payment down (an instalment or BNPL application).
            $eventName === 'reject' && $outcome === 'SUCCESS' => [WebhookKind::Payment, PaymentStatus::Failed],
            $eventName === 'authorize' && $outcome === 'SUCCESS' => [WebhookKind::Payment, PaymentStatus::Authorized],
            $outcome === 'SUCCESS' => [WebhookKind::Payment, PaymentStatus::Paid],
            $outcome === 'FAILURE' => [WebhookKind::Payment, PaymentStatus::Failed],
            default => [WebhookKind::Payment, self::statusOf($outcome)],
        };
        $transaction = Json::text($data, '/transactionId') ?? '';
        $order = Json::text($data, '/kashierOrderId');

        return new WebhookEvent(
            $config->name,
            $status,
            "{$eventName}:{$outcome}",
            "{$transaction}:{$eventName}:{$outcome}",
            kind: $kind,
            reference: Json::text($data, '/merchantOrderId'),
            providerReference: $order,
            transactionId: $order === null ? null : "{$order}:{$transaction}",
            amount: self::amountOf($data, '/amount', Json::text($data, '/currency')),
            method: self::methodOf($data),
            raw: Redactor::value($payload, $config->secretValues()),
        );
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        $apiKey = $config->secret('api_key');
        $fields = $request->fields();
        $received = $fields['signature'] ?? throw EgypayException::missingSignature($config->name);
        // Absent is `null`; present but empty stays empty.
        $message = implode('&', array_map(fn (string $key) => $key.'='.($fields[$key] ?? 'null'), self::REDIRECT_FIELDS));
        if (! Signature::hexEq(Signature::hmacSha256Hex($apiKey, $message), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }

        return new ReturnOutcome($fields['merchantOrderId'] ?? null, $fields['orderId'] ?? null, true);
    }

    private static function inquireSession(DriverConfig $config, PaymentRef $payment, string $session): Inquiry
    {
        $http = new HttpClient($config);
        $response = $http->ensure($http->get(self::api($config)."/v3/payment/sessions/{$session}/payment", self::headers($config)), self::errorFields(...));
        $body = is_array($response->body) && array_key_exists('data', $response->body) ? $response->body['data'] : $response->body;
        $rawStatus = Json::text($body, '/status') ?? 'UNKNOWN';
        // The session payment carries Kashier's `orderId` ("NA" until there is one) and no
        // transaction id: a refund then targets the order's pay transaction.
        $order = Json::text($body, '/kashierOrderId') ?? Json::text($body, '/orderId');
        if ($order !== null && strcasecmp($order, 'NA') === 0) {
            $order = null;
        }

        return new Inquiry(
            self::statusOf($rawStatus),
            $rawStatus,
            reference: Json::firstText($body, ['/merchantOrderId', '/order']) ?? $payment->reference,
            providerReference: $session,
            transactionId: self::compositeId($order, Json::text($body, '/transactionId')),
            amount: self::amountOf($body, '/amount', Json::text($body, '/currency')),
            method: self::methodOf($body),
            raw: $http->redact($response->body),
        );
    }

    /**
     * The newest payment transaction Kashier recorded for a reference (the transactions API
     * matches the merchant order id partially: only an exact match counts).
     *
     * @return array<string, mixed>|null
     */
    private static function findTransaction(DriverConfig $config, string $reference): ?array
    {
        $http = new HttpClient($config);
        $response = $http->ensure($http->get(
            self::api($config).'/v2/aggregator/transactions',
            ['Authorization' => $config->secret('secret_key')],
            [['search', $reference], ['sortType', '-1'], ['limit', '50']],
        ), self::errorFields(...));
        $body = $response->body;
        $records = null;
        if (is_array($body) && array_key_exists('body', $body)) {
            $records = $body['body'];
        } elseif (is_array($body) && array_key_exists('data', $body)) {
            $records = $body['data'];
        }
        if (! is_array($records) || ! array_is_list($records)) {
            return null;
        }
        foreach ($records as $record) {
            if (Json::text($record, '/merchantOrderId') !== $reference) {
                continue;
            }
            $kind = Json::text($record, '/type');
            if ($kind === null || strcasecmp($kind, 'PAYMENT') === 0) {
                return is_array($record) ? $record : null;
            }
        }

        return null;
    }

    /** A payment with no session (a saved-card charge), from Kashier's transaction record. */
    private static function inquireTransaction(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $record = self::findTransaction($config, $payment->reference);
        if ($record === null) {
            // Nothing recorded (yet): neither paid nor failed.
            return new Inquiry(PaymentStatus::Pending, 'NOT_FOUND', reference: $payment->reference);
        }

        return self::transactionInquiry($record, $payment);
    }

    /** @param  array<string, mixed>  $record */
    private static function transactionInquiry(array $record, PaymentRef $payment): Inquiry
    {
        $rawStatus = Json::firstText($record, ['/lastStatus', '/status']) ?? 'UNKNOWN';
        $status = match (true) {
            strcasecmp($rawStatus, 'Approved') === 0 => PaymentStatus::Paid,
            strcasecmp($rawStatus, 'Rejected') === 0 => PaymentStatus::Failed,
            default => self::orderStatusOf($rawStatus),
        };
        $order = Json::firstText($record, ['/id', '/order/orderId']);
        $currency = Json::text($record, '/currency');
        $amount = null;
        foreach (['/totalCapturedAmount', '/totalAuthorizedAmount', '/amount'] as $pointer) {
            $money = self::amountOf($record, $pointer, $currency);
            if ($money !== null && $money->minor > 0) {
                $amount = $money;
                break;
            }
        }
        $refunded = self::amountOf($record, '/totalRefundedAmount', $currency);

        return new Inquiry(
            $status,
            $rawStatus,
            reference: $payment->reference,
            providerReference: $order,
            transactionId: self::compositeId($order, Json::text($record, '/transactionId')),
            amount: $amount,
            refunded: $refunded !== null && $refunded->minor > 0 ? $refunded : null,
            method: self::methodOf($record),
            raw: Redactor::value($record, []),
        );
    }

    /**
     * The card a paid payment saved: the token on Kashier's transaction record, kept only if the
     * customer's saved-card list holds it (so a one-time token never becomes a saved card).
     */
    private static function savedCard(DriverConfig $config, PaymentRef $payment, string $customer): ?CardToken
    {
        $record = self::findTransaction($config, $payment->reference);
        if ($record === null) {
            return null;
        }
        $token = Json::text($record, '/sourceOfFunds/cardInfo/cardDataToken');
        if ($token === null) {
            return null;
        }
        $apiKey = $config->secret('api_key');
        $merchantId = $config->require('merchant_id');
        $http = new HttpClient($config);
        $response = $http->ensure($http->get(
            self::fep($config).'/v3/cards/customer',
            ['Kashier-Hash' => self::tokenizationHash($apiKey, $merchantId, $customer)],
            [['customerReference', $customer], ['merchantId', $merchantId]],
        ), self::errorFields(...));

        return self::savedCardOf($response->body, $token, $customer, $record);
    }

    /**
     * The saved card a token names in a Retrieve-tokens answer for a customer, with the brand
     * from the payment's transaction record; null when the customer's list doesn't hold it.
     *
     * @param  array<string, mixed>  $record
     */
    private static function savedCardOf(mixed $body, string $token, string $customer, array $record): ?CardToken
    {
        $methods = Json::at($body, '/response/paymentMethods');
        if (! is_array($methods) || ! array_is_list($methods)) {
            return null;
        }
        $saved = null;
        foreach ($methods as $method) {
            $owner = Json::text($method, '/customer/reference');
            if (Json::text($method, '/card/cardToken') === $token && ($owner === null || $owner === $customer)) {
                $saved = $method;
                break;
            }
        }
        if ($saved === null) {
            return null;
        }
        $number = Json::text($saved, '/card/number') ?? Json::text($record, '/sourceOfFunds/cardInfo/maskedCard') ?? '';
        $digits = (string) preg_replace('/[^0-9]/', '', $number);
        $month = Json::text($saved, '/card/expiry/month');
        $year = Json::text($saved, '/card/expiry/year');
        $month = $month !== null && preg_match('/^\+?\d{1,3}$/', $month) === 1 && (int) $month <= 255 ? (int) $month : null;
        $year = $year !== null && preg_match('/^\+?\d{1,5}$/', $year) === 1 && (int) $year <= 65535 ? (int) $year : null;
        if ($year !== null && $year < 100) {
            $year += 2000;
        }

        return new CardToken(
            $token,
            strlen($digits) >= 4 ? substr($digits, -4) : null,
            Json::text($record, '/sourceOfFunds/cardInfo/cardBrand'),
            $month,
            $year,
        );
    }

    /**
     * The checkout a pay-with-token answer describes: settled on creation (`CAPTURED`), held
     * (`AUTHORIZED`), waiting for 3-D Secure (a redirect URL), or declined.
     *
     * @param  array<string, mixed>  $sent
     */
    private static function tokenChargeCheckout(DriverConfig $config, CheckoutRequest $request, HttpClient $http, array $sent, mixed $body): Checkout
    {
        $response = is_array($body) && array_key_exists('response', $body) ? $body['response'] : null;
        $rawStatus = strtoupper(Json::text($response, '/status') ?? Json::text($body, '/status') ?? '');
        $order = Json::text($response, '/orderId');
        $redirect = Json::firstText($response, ['/authentication/redirectUrl', '/authentication/redirectURL']);
        $waiting = [PaymentStatus::Pending, CheckoutAction::awaitApproval('saved_card')];
        [$status, $action] = match ($rawStatus) {
            'CAPTURED', 'SUCCESS' => [PaymentStatus::Paid, CheckoutAction::awaitApproval('saved_card')],
            'AUTHORIZED' => [PaymentStatus::Authorized, CheckoutAction::awaitApproval('saved_card')],
            'AUTHENTICATION_INITIATED', 'PENDING', 'INITIATED' => $redirect !== null
                ? [PaymentStatus::RequiresAction, CheckoutAction::redirect($redirect)]
                : $waiting,
            // Kashier answered and turned the charge down: nothing was taken.
            'FAILURE', 'FAILED', 'DECLINED', 'REJECTED', 'ERROR' => throw $http->providerError(
                new HttpResponse(402, $body, Json::encode($body)),
                self::errorFields(...),
            ),
            // An answer this driver doesn't know: not settled, not refused; reconciliation asks.
            default => $waiting,
        };
        // What settles is what Kashier says it charged, not what was asked.
        $amount = in_array($status, [PaymentStatus::Paid, PaymentStatus::Authorized], true)
            ? self::amountOf($response, '/amount', Json::text($response, '/currency'))
                ?? throw EgypayException::decode($config->name, 'the token charge answer has no amount')
            : $request->amount;

        return new Checkout(
            $config->name,
            $request->reference,
            $order,
            $status,
            $action,
            $amount,
            $http->redact($sent),
            $http->redact($body),
        );
    }

    /** @param  array<string, mixed>  $body */
    private function operate(DriverConfig $config, PaymentRef $payment, array $body, Money $amount): OperationResult
    {
        // A saved-card charge settles on creation with only Kashier's order id.
        if ($payment->transactionId !== null && $payment->transactionId !== '') {
            $composite = $payment->transactionId;
        } elseif ($payment->providerReference !== null && self::isOrderId($payment->providerReference)) {
            $composite = $payment->providerReference;
        } else {
            $composite = $payment->requireTransactionId($config->name);
        }
        $order = $composite;
        $separator = strpos($composite, ':');
        if ($separator !== false) {
            $order = substr($composite, 0, $separator);
            $body['transaction']['targetTransactionId'] = substr($composite, $separator + 1);
        }
        // No transaction id: Kashier refunds (or voids) the order's pay transaction.
        $body['transaction'] = Json::map($body['transaction']);
        $http = new HttpClient($config);
        $response = $http->ensure($http->putJson(
            self::fep($config)."/v3/orders/{$order}",
            ['Authorization' => $config->secret('secret_key')],
            $body,
        ), self::errorFields(...));

        return new OperationResult(
            self::operationStatus($response->body),
            Json::firstText($response->body, ['/response/transactionId', '/transactionId']),
            $amount,
            $http->redact($response->body),
        );
    }

    private static function api(DriverConfig $config): string
    {
        return $config->baseUrl('https://test-api.kashier.io', 'https://api.kashier.io');
    }

    private static function fep(DriverConfig $config): string
    {
        return rtrim($config->get('fep_url') ?? ($config->mode->isLive() ? 'https://fep.kashier.io' : 'https://test-fep.kashier.io'), '/');
    }

    /** @return array<string, string> */
    private static function headers(DriverConfig $config): array
    {
        return ['Authorization' => $config->secret('secret_key'), 'api-key' => $config->secret('api_key')];
    }

    /** An RFC 3339 UTC timestamp, fractional seconds only when there are any. */
    private static function timestamp(Carbon $time): string
    {
        $time = $time->copy()->utc();
        $fraction = rtrim(sprintf('%06d', $time->micro), '0');

        return $time->format('Y-m-d\TH:i:s').($fraction === '' ? '' : '.'.$fraction).'Z';
    }

    /** @return list<mixed> */
    private static function signatureKeys(mixed $data): array
    {
        $keys = is_array($data) ? ($data['signatureKeys'] ?? null) : null;

        return is_array($keys) && array_is_list($keys) ? $keys : [];
    }

    /**
     * A value as Kashier's servers write it into the signed string: whole numbers without a
     * fraction (`100.0` is `100`), everything else as JSON text.
     */
    private static function signedText(mixed $value): string
    {
        if (is_float($value) && is_finite($value) && floor($value) === $value && abs($value) < 1e15) {
            return (string) (int) $value;
        }

        return Json::valueText($value);
    }

    /** @param  list<PaymentMethod>  $methods */
    private static function allowedMethods(array $methods): ?string
    {
        $out = [];
        foreach ($methods as $method) {
            $value = match ($method->type) {
                'card', 'meeza' => 'card',
                'wallet' => 'wallet',
                'bank_installments' => 'bank_installments',
                'bnpl' => $method->detail === 'valu' ? 'bnpl[valu]' : 'bnpl',
                'apple_pay' => 'apple_pay',
                'instapay' => 'instapay',
                'other' => (string) $method->detail,
                default => null,
            };
            if ($value !== null && ! in_array($value, $out, true)) {
                $out[] = $value;
            }
        }

        return $out === [] ? null : implode(',', $out);
    }

    private static function methodOf(mixed $data): ?PaymentMethod
    {
        $method = Json::text($data, '/method');
        if ($method === null) {
            return null;
        }

        return match ($method = strtolower($method)) {
            'card' => PaymentMethod::card(),
            'wallet' => PaymentMethod::wallet('any'),
            'bank_installments', 'installments' => PaymentMethod::bankInstallments(),
            'valu' => PaymentMethod::valu(),
            'bnpl' => PaymentMethod::bnpl('any'),
            default => PaymentMethod::other($method),
        };
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/status', '/error/code', '/response/code']),
            Json::firstText($body, ['/message', '/error/message', '/response/message', '/messages/en']),
        ];
    }

    private static function amountOf(mixed $value, string $pointer, ?string $currency): ?Money
    {
        $code = Currency::egp();
        if ($currency !== null) {
            try {
                $code = Currency::of($currency);
            } catch (EgypayException) {
                $code = Currency::egp();
            }
        }
        if (! is_array($value)) {
            return null;
        }
        $found = Json::at($value, $pointer);
        if ($found === null) {
            return null;
        }
        try {
            return Money::fromJsonMajor($found, $code);
        } catch (EgypayException) {
            return null;
        }
    }

    private static function compositeId(?string $order, ?string $transaction): ?string
    {
        if ($order === null) {
            return null;
        }

        return $transaction === null ? $order : "{$order}:{$transaction}";
    }

    private static function wantsSavedCard(CheckoutRequest $request): bool
    {
        return ($request->options['save_card'] ?? null) === true;
    }

    /** The customer reference a saved card lives under: the customer's own id. */
    private static function customerReference(CheckoutRequest $request): string
    {
        $id = $request->customer->id;
        if ($id === null || $id === '') {
            throw EgypayException::invalidRequest("a Kashier saved card needs the customer's id");
        }

        return $id;
    }

    /** A Kashier order status (the reconciliation vocabulary) as a payment status. */
    private static function orderStatusOf(string $raw): PaymentStatus
    {
        return match (strtoupper($raw)) {
            'CAPTURED' => PaymentStatus::Paid,
            'INITIATED', 'PENDING', 'AUTHENTICATION_INITIATED' => PaymentStatus::Pending,
            default => self::statusOf($raw),
        };
    }
}
