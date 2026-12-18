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
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\WebhookAck;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Operation;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Egypay\WebhookKind;
use Illuminate\Support\Carbon;
use Throwable;

/**
 * PaySky OMNI gateway: the PayForm Plus lightbox (there is no server-side create call), signed
 * server notifications and the FilterTransactions data service.
 *
 * Credentials: `secret_key` (hex). Options: `merchant_id`, `terminal_id`, `script_url`,
 * `inquiry_url`. The notification signature covers the amount, currency, merchant and terminal
 * but not the outcome (`ActionCode`) or your reference, so the webhook pipeline confirms with an
 * inquiry before settling. PaySky has no public refund or void API.
 */
final class PaySky extends AbstractGateway
{
    /** The fields a server notification's `SecureHash` covers. */
    public const NOTIFICATION_FIELDS = ['Amount', 'Currency', 'DateTimeLocalTrxn', 'MerchantId', 'TerminalId'];

    public function name(): string
    {
        return 'paysky';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secret_key'],
            ['merchant_id', 'terminal_id', 'script_url', 'inquiry_url'],
            ['secret_key', 'merchant_id', 'terminal_id'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Webhook],
            ['card', 'wallet', 'meeza'],
            signatureCoversOutcome: false,
            signedTimestamp: false,
            partialRefunds: false,
        );
    }

    /**
     * `UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))` with the fields sorted by
     * name; `config` when the secret isn't hex.
     *
     * @param  array<string, string>  $fields
     */
    public static function secureHash(string $secretHex, array $fields): string
    {
        $hex = trim($secretHex);
        if (strlen($hex) % 2 !== 0 || ($hex !== '' && ! ctype_xdigit($hex))) {
            throw EgypayException::config('the PaySky secret_key must be hex');
        }
        $key = (string) hex2bin($hex);
        ksort($fields, SORT_STRING);
        $message = implode('&', array_map(fn ($name, $value) => "{$name}={$value}", array_keys($fields), $fields));

        return strtoupper(bin2hex(Signature::hmacSha256($key, $message)));
    }

    /**
     * The notification fields a test or a replay tool signs, as a JSON object with its `SecureHash`.
     *
     * @param  array<string, string>  $fields
     * @return array<string, string>
     */
    public static function signedNotification(string $secretHex, array $fields): array
    {
        $signed = [];
        foreach (self::NOTIFICATION_FIELDS as $key) {
            $signed[$key] = $fields[$key] ?? '';
        }
        $fields['SecureHash'] = self::secureHash($secretHex, $signed);

        return $fields;
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $secret = $config->secret('secret_key');
        $merchant = $config->require('merchant_id');
        $terminal = $config->require('terminal_id');
        $when = self::now('YmdHi');
        $amount = (string) $request->amount->minor;
        $hash = self::secureHash($secret, [
            'Amount' => $amount,
            'DateTimeLocalTrxn' => $when,
            'MerchantId' => $merchant,
            'MerchantReference' => $request->reference,
            'TerminalId' => $terminal,
        ]);
        $params = [
            'AmountTrxn' => $amount,
            'MID' => $merchant,
            'MerchantReference' => $request->reference,
            'SecureHash' => $hash,
            'TID' => $terminal,
            'TrxDateTime' => $when,
        ];

        return new Checkout(
            $config->name,
            $request->reference,
            null,
            PaymentStatus::Pending,
            CheckoutAction::lightbox(self::scriptUrl($config), $params),
            $request->amount,
            Redactor::value($params, $config->secretValues()),
            null,
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $secret = $config->secret('secret_key');
        $merchant = $config->require('merchant_id');
        $terminal = $config->require('terminal_id');
        $when = self::now('ymdHis');
        $body = [
            'MerchantReference' => $payment->reference,
            'TerminalId' => $terminal,
            'MerchantId' => $merchant,
            'DisplayLength' => '10',
            'DisplayStart' => '0',
            'DateTimeLocalTrxn' => $when,
            'SecureHash' => self::secureHash($secret, [
                'DateTimeLocalTrxn' => $when,
                'MerchantId' => $merchant,
                'TerminalId' => $terminal,
            ]),
        ];
        $http = new HttpClient($config);
        $extract = fn (mixed $body): array => [null, Json::firstText($body, ['/Message'])];
        $response = $http->ensure($http->postJsonReadOnly(self::inquiryUrl($config), [], $body), $extract);
        if (is_array($response->body) && ($response->body['Success'] ?? null) === false) {
            throw $http->providerError($response, $extract);
        }
        $transactions = [];
        $days = is_array($response->body) ? ($response->body['Transactions'] ?? null) : null;
        foreach (Json::isList($days) ? $days : [] as $day) {
            $list = is_array($day) ? ($day['DateTransactions'] ?? null) : null;
            foreach (Json::isList($list) ? $list : [$day] as $transaction) {
                if (Json::text($transaction, '/MerchantReference') === $payment->reference) {
                    $transactions[] = $transaction;
                }
            }
        }
        $chosen = null;
        foreach ($transactions as $transaction) {
            $status = Json::text($transaction, '/Status');
            if ($status !== null && strcasecmp($status, 'approved') === 0) {
                $chosen = $transaction;
                break;
            }
        }
        $chosen ??= $transactions[0] ?? null;
        if ($chosen === null) {
            $inquiry = new Inquiry(PaymentStatus::Pending, 'not_found');
        } else {
            $statusText = Json::text($chosen, '/Status') ?? '';
            $kind = strtolower(Json::text($chosen, '/TransType') ?? '');
            $status = match (true) {
                strcasecmp($statusText, 'approved') !== 0 => PaymentStatus::Failed,
                str_contains($kind, 'refund') => PaymentStatus::Refunded,
                str_contains($kind, 'void') || str_contains($kind, 'reverse') => PaymentStatus::Voided,
                default => PaymentStatus::Paid,
            };
            $inquiry = new Inquiry($status, "{$statusText}:{$kind}");
            $minor = self::integer(Json::text($chosen, '/Amnt'));
            $inquiry->amount = $minor === null ? null : new Money($minor, self::currencyOf(Json::text($chosen, '/Currency')));
            $inquiry->transactionId = Json::firstText($chosen, ['/RRN', '/ReceiptNo', '/STAN']);
        }
        $inquiry->reference = $payment->reference;
        $inquiry->raw = $http->redact($response->body);

        return $inquiry;
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $secret = $config->secret('secret_key');
        $fields = $request->fields();
        $received = $fields['SecureHash'] ?? '';
        if ($received === '') {
            throw EgypayException::missingSignature($config->name);
        }
        $signed = [];
        foreach (self::NOTIFICATION_FIELDS as $key) {
            $signed[$key] = $fields[$key] ?? '';
        }
        if (! Signature::hexEq(self::secureHash($secret, $signed), $received)) {
            throw EgypayException::invalidSignature($config->name);
        }
        // A valid notification for another merchant or terminal is not ours.
        $merchant = $config->get('merchant_id');
        $terminal = $config->get('terminal_id');
        if (($merchant !== null && array_key_exists('MerchantId', $fields) && $fields['MerchantId'] !== $merchant)
            || ($terminal !== null && array_key_exists('TerminalId', $fields) && $fields['TerminalId'] !== $terminal)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $action = $fields['ActionCode'] ?? '';
        $txnType = array_key_exists('TxnType', $fields) ? $fields['TxnType'] : '1';
        [$kind, $status] = match (true) {
            $action === '00' && $txnType === '2' => [WebhookKind::Refund, PaymentStatus::Refunded],
            $action === '00' && $txnType === '3' => [WebhookKind::Void, PaymentStatus::Voided],
            $action === '00' && $txnType === '4' => [WebhookKind::Void, PaymentStatus::Paid],
            $action === '00' => [WebhookKind::Payment, PaymentStatus::Paid],
            default => [WebhookKind::Payment, PaymentStatus::Failed],
        };
        $system = self::firstNonEmpty($fields, ['SystemReference', 'NetworkReference']) ?? '';
        $event = new WebhookEvent(
            $config->name,
            $status,
            "{$action}:{$txnType}",
            "{$system}:".($fields['DateTimeLocalTrxn'] ?? '').":{$txnType}:{$action}",
        );
        $event->kind = $kind;
        $event->reference = self::firstNonEmpty($fields, ['MerchantReference']);
        $event->transactionId = $system === '' ? null : $system;
        $minor = array_key_exists('Amount', $fields) ? self::integer($fields['Amount']) : null;
        $event->amount = $minor === null ? null : new Money($minor, self::currencyOf($fields['Currency'] ?? null));
        $event->method = array_key_exists('PaidThrough', $fields) ? self::methodOf($fields['PaidThrough']) : null;
        $event->raw = Redactor::value(Json::map($fields), $config->secretValues());

        return $event;
    }

    public function webhookAck(): WebhookAck
    {
        return new WebhookAck(200, 'application/json', '{"Message":"Success","Success":true}');
    }

    private static function now(string $format): string
    {
        return Carbon::now()->format($format);
    }

    private static function scriptUrl(DriverConfig $config): string
    {
        return $config->get('script_url') ?? ($config->mode === Mode::Live
            ? 'https://cube.paysky.io:6006/js/LightBox.js'
            : 'https://grey.paysky.io:9006/invchost/JS/LightBox.js');
    }

    private static function inquiryUrl(DriverConfig $config): string
    {
        return $config->get('inquiry_url') ?? ($config->mode === Mode::Live
            ? 'https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions'
            : 'https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions');
    }

    /** A numeric (`818`) or alphabetic currency code; EGP when neither. */
    private static function currencyOf(?string $code): Currency
    {
        if ($code === null) {
            return Currency::egp();
        }
        if (preg_match('/^\+?\d+$/', $code) === 1 && strlen(ltrim($code, '+')) <= 5 && (int) ltrim($code, '+') <= 65535) {
            $numeric = Currency::fromNumeric((int) ltrim($code, '+'));
            if ($numeric !== null) {
                return $numeric;
            }
        }
        try {
            return Currency::of($code);
        } catch (Throwable) {
            return Currency::egp();
        }
    }

    private static function methodOf(string $paidThrough): PaymentMethod
    {
        return match ($lower = strtolower($paidThrough)) {
            'card' => PaymentMethod::card(),
            'tahweel', 'wallet' => PaymentMethod::wallet('any'),
            'mvisa', 'qr' => PaymentMethod::meeza(),
            default => PaymentMethod::other($lower),
        };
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
     * @param  array<string, string>  $fields
     * @param  list<string>  $keys
     */
    private static function firstNonEmpty(array $fields, array $keys): ?string
    {
        foreach ($keys as $key) {
            $value = $fields[$key] ?? null;
            if ($value !== null && $value !== '' && $value !== 'null') {
                return $value;
            }
        }

        return null;
    }
}
