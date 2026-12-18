<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Egypay\Drivers\PayPal\PayPalEvents;
use Egypay\Drivers\PayPal\PayPalOrders;
use Egypay\Drivers\PayPal\PayPalSignature;
use Egypay\Drivers\PayPal\PayPalTransmission;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\AbstractGateway;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\ConfigKeys;
use Egypay\Gateway\CurrencyFacts;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\KeyStore;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\ReturnOutcome;
use Egypay\Gateway\WebhookEvent;
use Egypay\Http\HttpClient;
use Egypay\Http\HttpResponse;
use Egypay\Language;
use Egypay\Operation;
use Egypay\OperationStatus;
use Egypay\PaymentStatus;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Cache;
use stdClass;
use Throwable;

/**
 * PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved
 * order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against
 * PayPal's signing certificate.
 *
 * Credentials: `client_id`, `client_secret`. Options: `webhook_id` (required: it is part of every
 * signed message), `base_url`, `verify` (`local`, the default, or `postback` to ask PayPal's
 * verify API), `cert_hosts` (comma-separated hosts the signing certificate may come from; default
 * `api.paypal.com` live, `api.sandbox.paypal.com` sandbox), `webhook_tolerance` (seconds a
 * delivery's transmission time may be off, default 4 days), `accept_simulator` (sandbox only:
 * accept the Webhooks Simulator's `WEBHOOK_ID`), `brand_name`, `expires_in` (seconds before an
 * unapproved order counts as expired, default 3 hours), `vault` (`true` saves the PayPal wallet
 * when the checkout asks to save it).
 *
 * PayPal has no EGP: route it with a currency PayPal takes. An approved order isn't paid until
 * the merchant captures it ({@see self::complete()}).
 */
final class PayPal extends AbstractGateway
{
    private const LIVE = 'https://api-m.paypal.com';

    private const SANDBOX = 'https://api-m.sandbox.paypal.com';

    /** @var array<string, array{0: string, 1: int}> OAuth tokens when no Laravel cache is bound */
    private static array $tokens = [];

    public function name(): string
    {
        return 'paypal';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['client_id', 'client_secret'],
            ['webhook_id', 'base_url', 'verify', 'cert_hosts', 'webhook_tolerance', 'accept_simulator', 'brand_name', 'expires_in', 'vault', 'account_country'],
            ['client_id', 'client_secret', 'webhook_id'],
        );
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Complete, Operation::Webhook, Operation::Return, Operation::ChargeSavedCard],
            ['paypal'],
            true,
            true,
            true,
            CurrencyFacts::currencies(PayPalOrders::CURRENCIES)->step('HUF', 100)->step('TWD', 100),
        );
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $body = self::orderBody($config, $request);
        $http = new HttpClient($config);
        $response = $this->post($config, '/v2/checkout/orders', $body, "egypay:{$request->reference}:create");
        if (self::issue($response) === 'DUPLICATE_INVOICE_ID') {
            // An order for this reference may already exist: in doubt, never fail over.
            throw EgypayException::provider($config->name, 409, 'DUPLICATE_INVOICE_ID', 'PayPal already has an order for this reference');
        }
        $order = $http->ensure($response, self::errorFields(...))->body;
        $id = Json::text($order, '/id') ?? throw EgypayException::decode($config->name, 'no order id');
        $url = self::payerAction($order) ?? throw EgypayException::decode($config->name, 'no payer-action link');

        return new Checkout($config->name, $request->reference, $id, PaymentStatus::Pending, CheckoutAction::redirect($url), $request->amount, $http->redact($body), $http->redact($order));
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $id = $payment->requireProviderReference($config->name);
        $url = self::base($config)."/v2/checkout/orders/{$id}";
        $response = $this->call($config, fn (HttpClient $http, string $token) => $http->get($url, ['Authorization' => "Bearer {$token}"]));

        return PayPalOrders::read($config, (new HttpClient($config))->ensure($response, self::errorFields(...))->body, $payment);
    }

    public function complete(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $id = $payment->requireProviderReference($config->name);
        $response = $this->post($config, "/v2/checkout/orders/{$id}/capture", new stdClass, "egypay:{$payment->reference}:complete");
        if ($response->successful()) {
            return PayPalOrders::read($config, $response->body, $payment);
        }
        $issue = self::issue($response);

        return match ($issue) {
            // Already captured (by an earlier call), or not approved yet: what the order says.
            'ORDER_ALREADY_CAPTURED', 'ORDER_NOT_APPROVED', 'PAYER_ACTION_REQUIRED', 'INSTRUMENT_DECLINED' => $this->inquire($config, $payment),
            'TRANSACTION_REFUSED', 'MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED' => new Inquiry(PaymentStatus::Failed, $issue, providerReference: $id, raw: (new HttpClient($config))->redact($response->body)),
            // Another request is completing it: in doubt, retried with the same request id.
            'PREVIOUS_REQUEST_IN_PROGRESS', 'ORDER_COMPLETION_IN_PROGRESS', 'RESOURCE_CONFLICT' => throw EgypayException::provider($config->name, 409, $issue, 'PayPal is still completing this order'),
            default => throw (new HttpClient($config))->providerError($response, self::errorFields(...)),
        };
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $capture = $payment->transactionId;
        if ($capture === null || $capture === '') {
            $capture = $this->inquire($config, $payment)->transactionId
                ?? throw EgypayException::invalidState($payment->reference, 'not captured', 'refunded');
        }
        $body = [
            'amount' => [
                'currency_code' => $request->amount->currency->code,
                'value' => PayPalOrders::amountValue($request->amount),
            ],
            'invoice_id' => $request->refundReference,
        ];
        if ($request->reason !== null) {
            $body['note_to_payer'] = mb_substr($request->reason, 0, 255);
        }
        $http = new HttpClient($config);
        $response = $http->ensure($this->post($config, "/v2/payments/captures/{$capture}/refund", $body, "egypay:{$request->refundReference}:refund"), self::errorFields(...));
        $status = match (Json::text($response->body, '/status') ?? '') {
            'COMPLETED' => OperationStatus::Succeeded,
            'FAILED', 'CANCELLED' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };

        return new OperationResult($status, Json::text($response->body, '/id'), $request->amount, $http->redact($response->body));
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        throw EgypayException::invalidRequest('charge a saved PayPal wallet through its saved card row');
    }

    public function chargeSaved(DriverConfig $config, CheckoutRequest $request, CardToken $card): Checkout
    {
        $body = [
            'intent' => 'CAPTURE',
            'purchase_units' => [[
                'reference_id' => 'default',
                'custom_id' => $request->reference,
                'invoice_id' => $request->reference,
                'amount' => [
                    'currency_code' => $request->amount->currency->code,
                    'value' => PayPalOrders::amountValue($request->amount),
                ],
            ]],
            'payment_source' => ['paypal' => ['vault_id' => $card->token]],
        ];
        $http = new HttpClient($config);
        $order = $http->ensure($this->post($config, '/v2/checkout/orders', $body, "egypay:{$request->reference}:create"), self::errorFields(...))->body;
        $id = Json::text($order, '/id') ?? throw EgypayException::decode($config->name, 'no order id');

        return new Checkout($config->name, $request->reference, $id, PayPalOrders::orderStatus($order), CheckoutAction::awaitApproval('paypal'), $request->amount, $http->redact($body), $http->redact($order));
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        // Verification needs the signing certificate: only verifyWebhook verifies.
        throw EgypayException::config("{$config->name}: PayPal webhooks are verified asynchronously");
    }

    public function verifyWebhook(DriverConfig $config, IncomingRequest $request, KeyStore $keys): WebhookEvent
    {
        $this->verifyTransmission($config, $request, $keys, Carbon::now()->getTimestamp());
        $event = $request->json($config->name);
        $parsed = PayPalEvents::parse($config, $event);
        $time = $request->headerValue(PayPalTransmission::HEADERS[1]);
        $parsed->signedAt = $time === null ? null : PayPalSignature::parseTime($time);

        return $parsed;
    }

    /**
     * Check a delivery's headers, fetch the certificate through `$keys` (only from an allowed
     * URL) and verify the signature over the raw body.
     *
     * @throws EgypayException missing_signature, invalid_signature (wrong algorithm, certificate
     *                         URL not allowed, bad signature), stale_callback, not_configured
     *                         (no webhook_id), and the key store's error when the certificate
     *                         can't be fetched (the provider retries)
     */
    public function verifyTransmission(DriverConfig $config, IncomingRequest $request, KeyStore $keys, int $now): void
    {
        $driver = $config->name;
        $transmission = PayPalTransmission::fromRequest($driver, $request);
        if ($transmission->algorithm !== PayPalSignature::AUTH_ALGO) {
            throw EgypayException::invalidSignature($driver);
        }
        $webhookId = $config->get('webhook_id') ?? throw EgypayException::notConfigured($driver, 'webhook_id');
        $window = $config->get('webhook_tolerance');
        $window = $window !== null && ctype_digit($window) && strlen($window) < 19 ? (int) $window : PayPalSignature::DEFAULT_TOLERANCE;
        $sent = PayPalSignature::parseTime($transmission->time) ?? throw EgypayException::invalidSignature($driver);
        if ($window > 0 && abs($now - $sent) > $window) {
            throw EgypayException::staleCallback($config->driver);
        }
        if ($config->get('verify') === 'postback') {
            $this->postback($config, $request, $transmission, $webhookId);

            return;
        }
        $url = PayPalSignature::trustedCertUrl($transmission->certUrl, PayPalSignature::certHosts($config))
            ?? throw EgypayException::invalidSignature($driver);
        $certificate = $keys->fetch($url);
        $ids = [$webhookId];
        if ($config->mode === Mode::Sandbox && in_array($config->get('accept_simulator'), ['true', '1'], true)) {
            $ids[] = PayPalSignature::SIMULATOR_WEBHOOK_ID;
        }
        foreach ($ids as $id) {
            $message = PayPalSignature::signedMessage($transmission->id, $transmission->time, $id, $request->body);
            if (PayPalSignature::verifyRsa($certificate, $message, $transmission->signature)) {
                return;
            }
        }

        throw EgypayException::invalidSignature($driver);
    }

    public function claimsWebhook(IncomingRequest $request): bool
    {
        foreach (PayPalTransmission::HEADERS as $name) {
            if ($request->headerValue($name) === null) {
                return false;
            }
        }

        return true;
    }

    public function webhookTolerance(): int
    {
        return PayPalSignature::DEFAULT_TOLERANCE;
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        // PayPal returns `?token=<order id>&PayerID=…`, unsigned: it only names the order.
        $token = $request->fields()['token'] ?? null;

        return new ReturnOutcome(null, $token !== null && $token !== '' ? $token : null, false);
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl(self::SANDBOX, self::LIVE);
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/details/0/issue', '/name', '/error']),
            Json::firstText($body, ['/details/0/description', '/message', '/error_description']),
        ];
    }

    /** The issue code of a PayPal error response. */
    private static function issue(HttpResponse $response): string
    {
        return Json::firstText($response->body, ['/details/0/issue', '/name']) ?? '';
    }

    private static function payerAction(mixed $order): ?string
    {
        $links = Json::at($order, '/links');
        foreach (is_array($links) ? $links : [] as $link) {
            if (in_array(Json::text($link, '/rel'), ['payer-action', 'approve'], true)) {
                return Json::text($link, '/href');
            }
        }

        return null;
    }

    /** @return array<string, mixed> */
    private static function orderBody(DriverConfig $config, CheckoutRequest $request): array
    {
        $unit = [
            'reference_id' => 'default',
            'custom_id' => $request->reference,
            'invoice_id' => $request->reference,
            'amount' => [
                'currency_code' => $request->amount->currency->code,
                'value' => PayPalOrders::amountValue($request->amount),
            ],
        ];
        if ($request->description !== null) {
            $unit['description'] = mb_substr($request->description, 0, 127);
        }
        $context = [
            'user_action' => 'PAY_NOW',
            'shipping_preference' => 'NO_SHIPPING',
            'locale' => $request->language === Language::Ar ? 'ar-EG' : 'en-US',
        ];
        if ($request->returnUrl !== null) {
            $url = $request->returnUrl;
            $context['return_url'] = $url;
            $context['cancel_url'] = $url.(str_contains($url, '?') ? '&' : '?').'cancelled=1';
        }
        $brand = $config->get('brand_name');
        if ($brand !== null) {
            $context['brand_name'] = mb_substr($brand, 0, 127);
        }
        $paypal = ['experience_context' => $context];
        $save = ($request->options['save_card'] ?? false) === true;
        if ($save && in_array($config->get('vault'), ['true', '1'], true)) {
            $attributes = ['vault' => [
                'store_in_vault' => 'ON_SUCCESS',
                'usage_type' => 'MERCHANT',
                'customer_type' => 'CONSUMER',
                'permit_multiple_payment_tokens' => false,
            ]];
            $customer = $request->options['provider_customer'] ?? null;
            if (is_string($customer)) {
                $attributes['customer'] = ['id' => $customer];
            }
            $paypal['attributes'] = $attributes;
        }

        return [
            'intent' => 'CAPTURE',
            'purchase_units' => [$unit],
            'payment_source' => ['paypal' => $paypal],
        ];
    }

    /** Ask PayPal's verify API, with the raw body spliced in as it was received. */
    private function postback(DriverConfig $config, IncomingRequest $request, PayPalTransmission $transmission, string $webhookId): void
    {
        $raw = $request->body;
        if (! mb_check_encoding($raw, 'UTF-8') || Json::tryDecode($raw) === null && trim($raw) !== 'null') {
            throw EgypayException::invalidSignature($config->name);
        }
        $field = fn (string $value) => Json::encode($value);
        $body = '{"auth_algo":'.$field($transmission->algorithm)
            .',"cert_url":'.$field($transmission->certUrl)
            .',"transmission_id":'.$field($transmission->id)
            .',"transmission_sig":'.$field($transmission->signature)
            .',"transmission_time":'.$field($transmission->time)
            .',"webhook_id":'.$field($webhookId)
            .',"webhook_event":'.$raw.'}';
        $url = self::base($config).'/v1/notifications/verify-webhook-signature';
        $response = $this->call($config, fn (HttpClient $http, string $token) => $http->postRawJson($url, ['Authorization' => "Bearer {$token}"], $body, true));
        if (Json::text($response->body, '/verification_status') !== 'SUCCESS') {
            throw EgypayException::invalidSignature($config->name);
        }
    }

    /**
     * A call with a bearer token; a `401` (PayPal refused before acting) refreshes the token and
     * retries once.
     *
     * @param  callable(HttpClient, string): HttpResponse  $send
     */
    private function call(DriverConfig $config, callable $send): HttpResponse
    {
        $response = $send(new HttpClient($config), $this->token($config, false));
        if ($response->status !== 401) {
            return $response;
        }

        return $send(new HttpClient($config), $this->token($config, true));
    }

    /**
     * POST JSON with a bearer token, a request id and the full representation back.
     *
     * @param  array<string, mixed>|stdClass  $body
     */
    private function post(DriverConfig $config, string $path, array|stdClass $body, string $requestId): HttpResponse
    {
        $url = self::base($config).$path;

        return $this->call($config, fn (HttpClient $http, string $token) => $http->postJson($url, [
            'Authorization' => "Bearer {$token}",
            'PayPal-Request-Id' => $requestId,
            'Prefer' => 'return=representation',
        ], $body));
    }

    /** An OAuth access token, cached until shortly before it expires. */
    private function token(DriverConfig $config, bool $fresh): string
    {
        $clientId = $config->secret('client_id');
        $secret = $config->secret('client_secret');
        // Client ids aren't secret: the cache is keyed by the secret too, so a config with
        // someone else's client id and a wrong secret never borrows their token.
        $key = 'egypay:paypal:token:'.Signature::sha256Hex(self::base($config).'|'.$clientId.'|'.Signature::sha256Hex($secret));
        $now = Carbon::now()->getTimestamp();
        if (! $fresh) {
            $cached = self::cached($key);
            if ($cached !== null && $cached[1] > $now) {
                return $cached[0];
            }
        }
        $http = new HttpClient($config);
        $response = $http->postForm(self::base($config).'/v1/oauth2/token', [
            'Authorization' => 'Basic '.base64_encode("{$clientId}:{$secret}"),
        ], [['grant_type', 'client_credentials']]);
        if ($response->status === 401) {
            throw EgypayException::notConfigured($config->name, 'valid client_id/client_secret (PayPal refused them)');
        }
        $response = $http->ensure($response, self::errorFields(...));
        $token = Json::text($response->body, '/access_token') ?? throw EgypayException::decode($config->name, 'no access token');
        $lifetime = Json::at($response->body, '/expires_in');
        $lifetime = is_int($lifetime) ? $lifetime : 3600;
        $ttl = max($lifetime - 300, 60);
        self::remember($key, [$token, $now + $ttl], $ttl);

        return $token;
    }

    /** @return array{0: string, 1: int}|null */
    private static function cached(string $key): ?array
    {
        $value = null;
        if (self::cacheAvailable()) {
            try {
                $value = Cache::get($key);
            } catch (Throwable) {
                // Fall back to this process's memory.
            }
        }
        $value ??= self::$tokens[$key] ?? null;

        return is_array($value) && is_string($value[0] ?? null) && is_int($value[1] ?? null) ? [$value[0], $value[1]] : null;
    }

    /** @param  array{0: string, 1: int}  $value */
    private static function remember(string $key, array $value, int $ttl): void
    {
        if (self::cacheAvailable()) {
            try {
                Cache::put($key, $value, $ttl);

                return;
            } catch (Throwable) {
                // Fall back to this process's memory.
            }
        }
        self::$tokens[$key] = $value;
    }

    private static function cacheAvailable(): bool
    {
        return function_exists('app') && app()->bound('cache');
    }
}
