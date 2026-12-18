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
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\Http\HttpResponse;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Operation;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Throwable;

/**
 * Fawaterak: `invoiceInitPay` (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup and
 * `hashKey` webhooks.
 *
 * Credentials: `api_key` (also the "vendor key" webhooks are signed with). Options: `base_url`,
 * `method_ids` (which Fawaterak `payment_method_id` serves each method:
 * `card=2,fawry=3,meeza=4,wallet=4,aman=…,masary=…`). The webhook `hashKey` covers the invoice
 * id, key and payment method but not the status or the amount, so the webhook pipeline settles
 * only from `getInvoiceData`. Fawaterak has no public refund or void API.
 */
final class Fawaterak extends AbstractGateway
{
    private const DEFAULT_METHOD_IDS = 'card=2,fawry=3,meeza=4,wallet=4';

    public function name(): string
    {
        return 'fawaterak';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(['api_key'], ['base_url', 'method_ids'], ['api_key']);
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Webhook],
            ['card', 'wallet', 'fawry_reference', 'meeza', 'kiosk', 'bnpl'],
            signatureCoversOutcome: false,
            signedTimestamp: false,
            partialRefunds: false,
        );
    }

    /** The string a paid webhook's `hashKey` is computed over. */
    public static function paidHashString(string $invoiceId, string $invoiceKey, string $paymentMethod): string
    {
        return "InvoiceId={$invoiceId}&InvoiceKey={$invoiceKey}&PaymentMethod={$paymentMethod}";
    }

    /** The string a cancellation/expiry webhook's `hashKey` is computed over. */
    public static function expiryHashString(string $referenceId, string $paymentMethod): string
    {
        return "referenceId={$referenceId}&PaymentMethod={$paymentMethod}";
    }

    /** The Fawaterak `payment_method_id` for a method; `invalid_request` when `method_ids` has none. */
    public static function methodId(DriverConfig $config, PaymentMethod $method): int|string
    {
        if ($method->type === 'other') {
            return self::idValue((string) $method->detail);
        }
        $key = match ($method->type) {
            'card' => 'card',
            'fawry_reference' => 'fawry',
            'meeza' => 'meeza',
            'wallet' => 'wallet',
            'kiosk' => match ($method->detail) {
                'aman' => 'aman',
                'masary' => 'masary',
                default => 'kiosk',
            },
            'bnpl' => 'valu',
            'bank_installments' => 'installments',
            'apple_pay' => 'apple_pay',
            'instapay' => 'instapay',
            'paypal' => 'paypal',
            'google_pay' => 'google_pay',
            default => 'link',
        };
        foreach (explode(',', $config->get('method_ids') ?? self::DEFAULT_METHOD_IDS) as $entry) {
            if (! str_contains($entry, '=')) {
                continue;
            }
            [$name, $id] = explode('=', $entry, 2);
            if (strcasecmp(trim($name), $key) === 0) {
                return self::idValue(trim($id));
            }
        }

        throw EgypayException::invalidRequest("no Fawaterak payment_method_id is configured for {$method} (set `{$key}=<id>` in method_ids)");
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $headers = self::bearer($config);
        $method = $request->primaryMethod() ?? PaymentMethod::card();
        $methodId = self::methodId($config, $method);
        $customer = $request->customer;
        $decimal = $request->amount->toDecimal();
        $redirection = [];
        if ($request->returnUrl !== null) {
            foreach (['successUrl', 'failUrl', 'pendingUrl'] as $key) {
                $redirection[$key] = $request->returnUrl;
            }
        }
        if ($request->webhookUrl !== null) {
            $redirection['webhookUrl'] = $request->webhookUrl;
        }
        $body = [
            'payment_method_id' => $methodId,
            'cartTotal' => str_contains($decimal, '.') ? (float) $decimal : (int) $decimal,
            'currency' => $request->amount->currency->code,
            'customer' => [
                'first_name' => $customer->firstNameOrNa(),
                'last_name' => $customer->lastNameOrNa(),
                'email' => $customer->email,
                'phone' => $customer->phone,
                'address' => $customer->street ?? 'NA',
            ],
            'redirectionUrls' => Json::map($redirection),
            'cartItems' => array_map(fn ($item) => [
                'name' => $item->name,
                'price' => $item->unitPrice->toDecimal(),
                'quantity' => (string) $item->quantity,
            ], $request->itemsOrTotal()),
            'payLoad' => ['reference' => $request->reference],
        ];
        if ($method->type === 'wallet') {
            $body['mobileWalletNumber'] = $request->optionString('wallet_phone') ?? $customer->phone;
        }
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->postJson(self::base($config).'/api/v2/invoiceInitPay', $headers, $body));
        $data = is_array($response->body) && array_key_exists('data', $response->body) ? $response->body['data'] : null;
        $invoice = Json::text($data, '/invoice_id') ?? throw EgypayException::decode($config->name, 'the response has no invoice_id');
        $payment = is_array($data) && array_key_exists('payment_data', $data) ? $data['payment_data'] : null;
        $referenceCode = function (string $pointer, string $network, ?string $qr) use ($payment): ?CheckoutAction {
            $code = Json::text($payment, $pointer);

            return $code === null ? null : CheckoutAction::referenceCode(
                $code,
                $network,
                Json::text($payment, '/expireDate'),
                $qr === null ? null : Json::text($payment, $qr),
            );
        };
        $redirect = Json::text($payment, '/redirectTo');
        $action = ($redirect === null ? null : CheckoutAction::redirect($redirect))
            ?? $referenceCode('/fawryCode', 'fawry', null)
            ?? $referenceCode('/meezaReference', 'meeza', '/meezaQrCode')
            ?? $referenceCode('/amanCode', 'aman', null)
            ?? $referenceCode('/masaryCode', 'masary', null)
            ?? throw EgypayException::decode($config->name, 'payment_data has no redirect URL or payment code');

        return new Checkout(
            $config->name,
            $request->reference,
            $invoice,
            PaymentStatus::Pending,
            $action,
            $request->amount,
            $http->redact($body),
            $http->redact($response->body),
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $invoice = $payment->requireProviderReference($config->name);
        $http = new HttpClient($config);
        $response = self::ensureOk($http, $http->get(self::base($config)."/api/v2/getInvoiceData/{$invoice}", self::bearer($config)));
        $data = is_array($response->body) && array_key_exists('data', $response->body) ? $response->body['data'] : null;
        $paidValue = is_array($data) && array_key_exists('paid', $data) ? $data['paid'] : null;
        $paid = match (true) {
            is_int($paidValue) => $paidValue === 1,
            is_bool($paidValue) => $paidValue,
            is_string($paidValue) => $paidValue === '1' || strcasecmp($paidValue, 'true') === 0,
            default => false,
        };
        $rawStatus = Json::text($data, '/status_text') ?? ($paid ? 'paid' : 'unpaid');
        $status = $paid ? PaymentStatus::Paid : match (strtolower($rawStatus)) {
            'expired' => PaymentStatus::Expired,
            'canceled', 'cancelled' => PaymentStatus::Cancelled,
            'failed' => PaymentStatus::Failed,
            'refunded' => PaymentStatus::Refunded,
            default => PaymentStatus::Pending,
        };
        $inquiry = new Inquiry($status, $rawStatus);
        $inquiry->reference = $payment->reference;
        $inquiry->providerReference = $invoice;
        $inquiry->transactionId = Json::firstText($data, ['/referenceNumber', '/invoice_transaction_id']);
        $currency = $payment->amount->currency;
        $code = Json::text($data, '/currency');
        if ($code !== null) {
            try {
                $currency = Currency::of($code);
            } catch (Throwable) {
                $currency = $payment->amount->currency;
            }
        }
        $inquiry->amount = null;
        if (is_array($data) && array_key_exists('total', $data)) {
            try {
                $inquiry->amount = Money::fromJsonMajor($data['total'], $currency);
            } catch (Throwable) {
                $inquiry->amount = null;
            }
        }
        $method = Json::text($data, '/payment_method');
        $inquiry->method = $method === null ? null : self::methodOf($method);
        $inquiry->raw = $http->redact($response->body);

        return $inquiry;
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $key = $config->secret('api_key');
        // Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive
        // as a form.
        $payload = Json::tryDecode($request->body);
        if (! is_array($payload) || (array_is_list($payload) && ! ($payload === [] && trim($request->body) === '{}'))) {
            $form = $request->form();
            if ($form === []) {
                throw EgypayException::missingSignature($config->name);
            }
            $payload = [];
            foreach ($form as [$name, $value]) {
                $payload[$name] = $value;
            }
        }
        $received = Json::text($payload, '/hashKey') ?? throw EgypayException::missingSignature($config->name);
        $invoice = Json::text($payload, '/invoice_id');
        if ($invoice !== null) {
            $invoiceKey = Json::text($payload, '/invoice_key') ?? '';
            $method = Json::text($payload, '/payment_method') ?? '';
            $expected = Signature::hmacSha256Hex($key, self::paidHashString($invoice, $invoiceKey, $method));
            if (! Signature::hexEq($expected, $received)) {
                throw EgypayException::invalidSignature($config->name);
            }
            $rawStatus = Json::text($payload, '/invoice_status') ?? '';
            $status = match (strtolower($rawStatus)) {
                'paid' => PaymentStatus::Paid,
                'expired' => PaymentStatus::Expired,
                'canceled', 'cancelled', 'unpaid' => PaymentStatus::Cancelled,
                'failed' => PaymentStatus::Failed,
                default => PaymentStatus::Pending,
            };
            // Only signed fields locate the payment: the invoice id. The status is a hint the
            // pipeline confirms with getInvoiceData.
            $event = new WebhookEvent($config->name, $status, $rawStatus, "{$invoice}:{$rawStatus}");
            $event->providerReference = $invoice;
            $event->transactionId = Json::text($payload, '/referenceNumber');
            $event->method = self::methodOf($method);
            $event->raw = Redactor::value($payload, $config->secretValues());

            return $event;
        }
        $referenceId = Json::text($payload, '/referenceId');
        if ($referenceId !== null) {
            $method = Json::firstText($payload, ['/paymentMethod', '/payment_method']) ?? '';
            $expected = Signature::hmacSha256Hex($key, self::expiryHashString($referenceId, $method));
            if (! Signature::hexEq($expected, $received)) {
                throw EgypayException::invalidSignature($config->name);
            }
            $rawStatus = Json::text($payload, '/status') ?? 'EXPIRED';
            $status = strcasecmp($rawStatus, 'EXPIRED') === 0 ? PaymentStatus::Expired : PaymentStatus::Cancelled;
            $event = new WebhookEvent($config->name, $status, $rawStatus, "{$referenceId}:{$rawStatus}");
            $event->transactionId = $referenceId;
            $event->method = self::methodOf($method);
            $event->raw = Redactor::value($payload, $config->secretValues());

            return $event;
        }

        // A failed notification with a `hashKey` is verified above like a paid one (the docs give
        // it the same formula); refund notifications carry no signature at all: reject them.
        throw EgypayException::missingSignature($config->name);
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl('https://staging.fawaterk.com', 'https://app.fawaterk.com');
    }

    /** An id as a JSON number when it is an i64, as text otherwise. */
    private static function idValue(string $id): int|string
    {
        if (preg_match('/^[+-]?\d+$/', $id) === 1) {
            $digits = ltrim(ltrim($id, '+-'), '0');
            $limit = str_starts_with($id, '-') ? '9223372036854775808' : '9223372036854775807';
            if (strlen($digits) < 19 || (strlen($digits) === 19 && strcmp($digits, $limit) <= 0)) {
                return (int) $id;
            }
        }

        return $id;
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        $message = Json::firstText($body, ['/message', '/data/message']);
        if ($message === null && is_array($body) && array_key_exists('message', $body)) {
            $message = Json::encode($body['message']);
        }

        return [Json::firstText($body, ['/status']), $message];
    }

    private static function ensureOk(HttpClient $http, HttpResponse $response): HttpResponse
    {
        $response = $http->ensure($response, self::errorFields(...));
        $status = Json::text($response->body, '/status');
        if ($status !== null && $status !== 'success') {
            throw $http->providerError($response, self::errorFields(...));
        }

        return $response;
    }

    /** @return array<string, string> */
    private static function bearer(DriverConfig $config): array
    {
        return ['Authorization' => 'Bearer '.$config->secret('api_key')];
    }

    private static function methodOf(string $name): PaymentMethod
    {
        $lower = strtolower($name);

        return match (true) {
            str_contains($lower, 'fawry') => PaymentMethod::fawryReference(),
            str_contains($lower, 'meeza') => PaymentMethod::meeza(),
            str_contains($lower, 'aman') => PaymentMethod::aman(),
            str_contains($lower, 'masary') => PaymentMethod::masary(),
            str_contains($lower, 'wallet') || str_contains($lower, 'vodafone') => PaymentMethod::wallet('any'),
            str_contains($lower, 'card') || str_contains($lower, 'visa') || str_contains($lower, 'master') => PaymentMethod::card(),
            str_contains($lower, 'valu') => PaymentMethod::valu(),
            default => PaymentMethod::other($lower),
        };
    }
}
