<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Egypay\Drivers\Stripe\StripeAmounts;
use Egypay\Drivers\Stripe\StripeEvents;
use Egypay\Drivers\Stripe\StripeSignature;
use Egypay\Drivers\Stripe\StripeStatus;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\AbstractGateway;
use Egypay\Gateway\Capabilities;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\ConfigKeys;
use Egypay\Gateway\CurrencyFacts;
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
use Egypay\PaymentStatus;
use Egypay\Support\Json;
use Illuminate\Support\Carbon;

/**
 * Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
 * cancellation, saved cards charged off-session, and `Stripe-Signature` webhooks (disputes
 * included).
 *
 * Credentials: `secret_key` (`sk_test_…`/`rk_test_…` in sandbox mode, `sk_live_…`/`rk_live_…` in
 * live mode: a key that contradicts the mode is refused) and `webhook_secret` (the endpoint's
 * `whsec_…`; several, comma-separated, while rolling it). Options: `base_url`, `api_version`
 * (the `Stripe-Version` header), `ui_mode` (`hosted_page`, the default, or `embedded_page`),
 * `capture` (`manual` holds the money for a later capture), `adaptive_pricing` (`false` turns
 * Stripe's currency localisation off), `account_country` (`AE` allows the three-decimal
 * currencies), `publishable_key`, `webhook_tolerance` (seconds, checked in both directions).
 *
 * Webhook endpoints must send snapshot events with an API version of the same release train as
 * {@see self::API_VERSION}: the signature then covers the amount. Thin events are refused.
 */
final class Stripe extends AbstractGateway
{
    /** The API version egypay is written against (sent as `Stripe-Version`). */
    public const API_VERSION = '2026-12-16.endive';

    /** The query parameter added to the success URL (Stripe fills in `{CHECKOUT_SESSION_ID}`). */
    public const RETURN_SESSION_PARAM = 'session_id';

    private const HOST = 'https://api.stripe.com';

    public function name(): string
    {
        return 'stripe';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(
            ['secret_key', 'webhook_secret'],
            ['base_url', 'api_version', 'ui_mode', 'capture', 'adaptive_pricing', 'account_country', 'publishable_key', 'webhook_tolerance'],
            ['secret_key', 'webhook_secret'],
        );
    }

    public function capabilities(): Capabilities
    {
        // The minimums are Stripe's documented ones; three-decimal amounts are kept to multiples
        // of 10, the safe choice until Stripe documents the rule.
        return new Capabilities(
            [Operation::Checkout, Operation::Inquire, Operation::Refund, Operation::Void, Operation::Capture, Operation::Cancel, Operation::Webhook, Operation::Return, Operation::ChargeSavedCard],
            ['card', 'apple_pay', 'google_pay', 'link'],
            true,
            true,
            true,
            (new CurrencyFacts)
                ->minimum('USD', 50)
                ->minimum('EUR', 50)
                ->minimum('GBP', 30)
                ->minimum('AED', 200)
                ->step('BHD', 10)
                ->step('JOD', 10)
                ->step('KWD', 10)
                ->step('OMR', 10)
                ->step('TND', 10),
        );
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $code = $request->amount->currency->code;
        if (in_array($code, StripeAmounts::THREE_DECIMAL, true) && strcasecmp($config->get('account_country') ?? '', 'AE') !== 0) {
            throw EgypayException::invalidRequest("Stripe takes {$code} only on UAE accounts (account_country=AE)");
        }
        $currency = strtolower($code);
        $form = [
            ['mode', 'payment'],
            ['client_reference_id', $request->reference],
            ['metadata[egypay_reference]', $request->reference],
            ['payment_intent_data[metadata][egypay_reference]', $request->reference],
            ['locale', $request->language === Language::Ar ? 'ar' : 'en'],
        ];
        // The lines must add up to the attempt's amount (a surcharge or a conversion breaks the
        // items' sum): one line for the whole amount then.
        $items = $request->itemsOrTotal();
        $sum = 0;
        $sameCurrency = true;
        foreach ($items as $item) {
            $sum += $item->unitPrice->minor * $item->quantity;
            $sameCurrency = $sameCurrency && $item->unitPrice->currency->equals($request->amount->currency);
        }
        $lines = [];
        if ($sum === $request->amount->minor && $sameCurrency) {
            foreach ($items as $item) {
                $lines[] = [$item->name, $item->unitPrice, $item->quantity];
            }
        } else {
            $lines[] = [$request->description ?? "Order {$request->reference}", $request->amount, 1];
        }
        foreach ($lines as $i => [$name, $price, $quantity]) {
            $prefix = "line_items[{$i}]";
            $form[] = ["{$prefix}[quantity]", (string) $quantity];
            $form[] = ["{$prefix}[price_data][currency]", $currency];
            $form[] = ["{$prefix}[price_data][unit_amount]", (string) StripeAmounts::toWire($price)];
            $name = mb_substr($name, 0, 250);
            $form[] = ["{$prefix}[price_data][product_data][name]", trim($name) === '' ? $request->reference : $name];
        }
        $metadata = $request->metadata;
        ksort($metadata, SORT_STRING);
        foreach ($metadata as $key => $value) {
            $key = (string) $key;
            if (is_string($value) && strlen($key) <= 40 && ! str_starts_with($key, 'egypay_')) {
                $form[] = ["metadata[{$key}]", mb_substr($value, 0, 500)];
            }
        }
        $embedded = in_array($config->get('ui_mode'), ['embedded_page', 'embedded'], true);
        if ($embedded) {
            $form[] = ['ui_mode', 'embedded_page'];
            if ($request->returnUrl === null) {
                throw EgypayException::invalidRequest('an embedded Stripe Checkout needs a return URL');
            }
            $form[] = ['return_url', self::returnUrlWithSession($request->returnUrl)];
        } elseif ($request->returnUrl !== null) {
            $form[] = ['success_url', self::returnUrlWithSession($request->returnUrl)];
            $form[] = ['cancel_url', self::withParam($request->returnUrl, 'cancelled=1')];
        }
        $seconds = min(max($request->expiresIn ?? 24 * 3600, 1800), 24 * 3600);
        $form[] = ['expires_at', (string) (Carbon::now()->getTimestamp() + $seconds)];
        $customer = $request->options['provider_customer'] ?? null;
        $save = ($request->options['save_card'] ?? false) === true;
        if (is_string($customer)) {
            $form[] = ['customer', $customer];
        } else {
            if ($request->customer->email !== '') {
                $form[] = ['customer_email', $request->customer->email];
            }
            if ($save) {
                $form[] = ['customer_creation', 'always'];
            }
        }
        if ($save) {
            $form[] = ['payment_intent_data[setup_future_usage]', 'off_session'];
        }
        if ($config->get('capture') === 'manual') {
            $form[] = ['payment_intent_data[capture_method]', 'manual'];
        }
        if (in_array($config->get('adaptive_pricing'), ['false', '0', 'off'], true)) {
            $form[] = ['adaptive_pricing[enabled]', 'false'];
        }
        $types = [];
        foreach ($request->methods as $method) {
            $kind = StripeStatus::methodType($method);
            if (! in_array($kind, $types, true)) {
                $types[] = $kind;
            }
        }
        foreach ($types as $i => $kind) {
            $form[] = ["payment_method_types[{$i}]", $kind];
        }
        $http = new HttpClient($config);
        $response = $http->ensure(
            $http->postForm(self::base($config).'/v1/checkout/sessions', self::withKey($config, "egypay:{$request->reference}:checkout"), $form),
            self::errorFields(...),
        );
        $session = Json::text($response->body, '/id') ?? throw EgypayException::decode($config->name, 'the session has no id');
        if ($embedded) {
            $action = CheckoutAction::hostedSession(Json::text($response->body, '/client_secret') ?? '', '', 'https://js.stripe.com/v3/', $config->get('publishable_key'));
        } else {
            $action = CheckoutAction::redirect(Json::text($response->body, '/url') ?? throw EgypayException::decode($config->name, 'the session has no url'));
        }

        return new Checkout($config->name, $request->reference, $session, PaymentStatus::Pending, $action, $request->amount, $http->redact(self::formMap($form)), $http->redact($response->body));
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $id = $payment->requireProviderReference($config->name);
        $http = new HttpClient($config);
        $fallback = $payment->amount->currency;
        if (str_starts_with($id, 'pi_')) {
            $intent = $http->ensure($http->get(self::base($config)."/v1/payment_intents/{$id}", self::headers($config), [
                ['expand[]', 'latest_charge.balance_transaction'],
                ['expand[]', 'payment_method'],
            ]), self::errorFields(...))->body;
            $raw = Json::text($intent, '/status') ?? '';
            $inquiry = new Inquiry(StripeStatus::intent($raw, false), $raw);
            $inquiry->reference = Json::text($intent, '/metadata/egypay_reference');
            $inquiry->providerReference = $id;
            self::readIntent($inquiry, $intent, $fallback);
            $inquiry->raw = $http->redact($intent);

            return $inquiry;
        }
        $session = $http->ensure($http->get(self::base($config)."/v1/checkout/sessions/{$id}", self::headers($config), [
            ['expand[]', 'payment_intent'],
            ['expand[]', 'payment_intent.latest_charge.balance_transaction'],
            ['expand[]', 'payment_intent.payment_method'],
        ]), self::errorFields(...))->body;
        $raw = (Json::text($session, '/status') ?? '').':'.(Json::text($session, '/payment_status') ?? '');
        $inquiry = new Inquiry(StripeStatus::session($session), $raw);
        $inquiry->reference = Json::firstText($session, ['/metadata/egypay_reference', '/client_reference_id']);
        $inquiry->providerReference = $id;
        $intent = Json::at($session, '/payment_intent');
        if (StripeStatus::isObject($intent)) {
            self::readIntent($inquiry, $intent, $fallback);
        } elseif ($inquiry->status === PaymentStatus::Paid) {
            $inquiry->amount = StripeAmounts::at($session, '/amount_total', $fallback);
        }
        $inquiry->raw = $http->redact($session);

        return $inquiry;
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $intent = $this->intentId($config, $payment);
        $form = [
            ['payment_intent', $intent],
            ['amount', (string) StripeAmounts::toWire($request->amount)],
            ['metadata[egypay_reference]', $payment->reference],
            ['metadata[egypay_refund]', $request->refundReference],
        ];
        if (in_array($request->reason, ['duplicate', 'fraudulent', 'requested_by_customer'], true)) {
            $form[] = ['reason', $request->reason];
        }
        $body = $this->post($config, '/v1/refunds', $form, "egypay:{$request->refundReference}:refund");
        $status = match (Json::text($body, '/status') ?? '') {
            'succeeded' => OperationStatus::Succeeded,
            'failed', 'canceled' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };

        return new OperationResult($status, Json::text($body, '/id'), $request->amount, (new HttpClient($config))->redact($body));
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $intent = $this->intentId($config, $payment);
        $body = $this->post($config, "/v1/payment_intents/{$intent}/cancel", [], "egypay:{$payment->reference}:cancel");

        return new OperationResult(StripeStatus::operation(Json::text($body, '/status') ?? ''), Json::text($body, '/id'), $payment->amount, (new HttpClient($config))->redact($body));
    }

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult
    {
        $intent = $this->intentId($config, $payment);
        $wire = StripeAmounts::toWire($amount);
        $body = $this->post($config, "/v1/payment_intents/{$intent}/capture", [['amount_to_capture', (string) $wire]], "egypay:{$payment->reference}:capture:{$wire}");

        return new OperationResult(StripeStatus::operation(Json::text($body, '/status') ?? ''), Json::text($body, '/id'), $amount, (new HttpClient($config))->redact($body));
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $id = $payment->requireProviderReference($config->name);
        if (str_starts_with($id, 'pi_')) {
            return $this->void($config, $payment);
        }
        $body = $this->post($config, "/v1/checkout/sessions/{$id}/expire", [], "egypay:{$payment->reference}:cancel");
        $expired = Json::text($body, '/status') === 'expired';

        return new OperationResult($expired ? OperationStatus::Succeeded : OperationStatus::Failed, Json::text($body, '/id'), $payment->amount, (new HttpClient($config))->redact($body));
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        throw EgypayException::invalidRequest('a saved Stripe card needs its customer: charge it through the saved card');
    }

    public function chargeSaved(DriverConfig $config, CheckoutRequest $request, CardToken $card): Checkout
    {
        $customer = $card->providerCustomer ?? throw EgypayException::invalidRequest('a saved Stripe card needs its customer');
        $form = [
            ['amount', (string) StripeAmounts::toWire($request->amount)],
            ['currency', strtolower($request->amount->currency->code)],
            ['customer', $customer],
            ['payment_method', $card->token],
            ['off_session', 'true'],
            ['confirm', 'true'],
            ['metadata[egypay_reference]', $request->reference],
            ['metadata[egypay_flow]', 'off_session'],
        ];
        $http = new HttpClient($config);
        $response = $http->ensure(
            $http->postForm(self::base($config).'/v1/payment_intents', self::withKey($config, "egypay:{$request->reference}:charge"), $form),
            self::errorFields(...),
        );
        $intent = $response->body;
        $id = Json::text($intent, '/id') ?? throw EgypayException::decode($config->name, 'the payment intent has no id');

        return new Checkout(
            $config->name,
            $request->reference,
            $id,
            StripeStatus::intent(Json::text($intent, '/status') ?? '', false),
            CheckoutAction::awaitApproval('card'),
            $request->amount,
            $http->redact(self::formMap($form)),
            $http->redact($response->body),
        );
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $secrets = array_map('trim', explode(',', $config->secret('webhook_secret')));
        $signedAt = StripeSignature::verify(
            $config->name,
            $request->headerValue(StripeSignature::HEADER),
            $request->body,
            $secrets,
            Carbon::now()->getTimestamp(),
            self::tolerance($config),
        );

        return StripeEvents::parse($config, $request->json($config->name), $signedAt);
    }

    public function claimsWebhook(IncomingRequest $request): bool
    {
        return $request->headerValue(StripeSignature::HEADER) !== null;
    }

    public function webhookTolerance(): int
    {
        return StripeSignature::DEFAULT_TOLERANCE;
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        // The return is unsigned: it only names the session to ask about.
        $session = $request->fields()[self::RETURN_SESSION_PARAM] ?? null;

        return new ReturnOutcome(null, $session !== null && $session !== '' && ! str_contains($session, '{') ? $session : null, false);
    }

    private static function base(DriverConfig $config): string
    {
        return $config->baseUrl(self::HOST, self::HOST);
    }

    /** The secret key, refused when its prefix contradicts the mode (a sandbox config never charges live). */
    private static function secretKey(DriverConfig $config): string
    {
        $key = $config->secret('secret_key');
        $live = str_starts_with($key, 'sk_live_') || str_starts_with($key, 'rk_live_');
        $test = str_starts_with($key, 'sk_test_') || str_starts_with($key, 'rk_test_');
        $expectedLive = $config->mode === Mode::Live;
        if (($expectedLive && $test) || (! $expectedLive && $live)) {
            throw EgypayException::notConfigured($config->name, 'a '.($expectedLive ? 'live' : 'test').' secret_key (the key\'s prefix contradicts the mode)');
        }

        return $key;
    }

    /** @return array<string, string> */
    private static function headers(DriverConfig $config): array
    {
        return [
            'Authorization' => 'Bearer '.self::secretKey($config),
            'Stripe-Version' => $config->get('api_version') ?? self::API_VERSION,
        ];
    }

    /** @return array<string, string> */
    private static function withKey(DriverConfig $config, string $key): array
    {
        return self::headers($config) + ['Idempotency-Key' => $key];
    }

    private static function tolerance(DriverConfig $config): int
    {
        $value = $config->get('webhook_tolerance');

        return $value !== null && ctype_digit($value) && strlen($value) < 19 ? (int) $value : StripeSignature::DEFAULT_TOLERANCE;
    }

    /** @return array{0: ?string, 1: ?string} */
    private static function errorFields(mixed $body): array
    {
        return [
            Json::firstText($body, ['/error/decline_code', '/error/code', '/error/type']),
            Json::text($body, '/error/message'),
        ];
    }

    private static function withParam(string $url, string $param): string
    {
        return $url.(str_contains($url, '?') ? '&' : '?').$param;
    }

    private static function returnUrlWithSession(string $url): string
    {
        return self::withParam($url, self::RETURN_SESSION_PARAM.'={CHECKOUT_SESSION_ID}');
    }

    /**
     * @param  list<array{0: string, 1: string}>  $form
     * @return array<string, string>
     */
    private static function formMap(array $form): array
    {
        $map = [];
        foreach ($form as [$key, $value]) {
            $map[$key] = $value;
        }
        ksort($map, SORT_STRING);

        return $map;
    }

    /**
     * Inquiry fields from a PaymentIntent (expanded `latest_charge` and `payment_method`).
     *
     * @param  array<mixed>|mixed  $intent
     */
    private static function readIntent(Inquiry $inquiry, mixed $intent, Currency $fallback): void
    {
        $inquiry->transactionId = Json::text($intent, '/id');
        $charge = Json::at($intent, '/latest_charge');
        $charge = StripeStatus::isObject($charge) ? $charge : null;
        if ($inquiry->status === PaymentStatus::Paid) {
            $inquiry->amount = StripeAmounts::at($intent, '/amount_received', $fallback);
            if ($charge !== null) {
                $inquiry->status = StripeStatus::refunded($charge, $inquiry->status);
                $refunded = StripeAmounts::at($charge, '/amount_refunded', $fallback);
                $inquiry->refunded = $refunded !== null && $refunded->minor > 0 ? $refunded : null;
            }
        }
        if ($charge !== null) {
            $kind = Json::text($charge, '/payment_method_details/type');
            $inquiry->method = $kind === null ? null : StripeStatus::method($kind, Json::text($charge, '/payment_method_details/card/wallet/type'));
            $inquiry->payerCountry = Json::text($charge, '/payment_method_details/card/country');
            $balance = $charge['balance_transaction'] ?? null;
            if (StripeStatus::isObject($balance)) {
                $net = $balance['net'] ?? null;
                $currency = StripeAmounts::currency(Json::text($balance, '/currency'));
                if (is_int($net) && $currency !== null) {
                    $inquiry->settled = StripeAmounts::fromWire($net, $currency);
                }
            }
        }
        $details = Json::at($intent, '/presentment_details');
        if (is_array($details)) {
            $amount = $details['presentment_amount'] ?? null;
            $currency = StripeAmounts::currency(Json::text($details, '/presentment_currency'));
            if (is_int($amount) && $currency !== null) {
                $inquiry->customerPaid = StripeAmounts::fromWire($amount, $currency);
            }
        }
        $inquiry->card = self::savedCard($intent);
    }

    /**
     * The saved card a PaymentIntent set up for later off-session charges.
     *
     * @param  array<mixed>|mixed  $intent
     */
    private static function savedCard(mixed $intent): ?CardToken
    {
        if (Json::text($intent, '/setup_future_usage') !== 'off_session') {
            return null;
        }
        $customer = Json::firstText($intent, ['/customer/id', '/customer']);
        if ($customer === null || ! is_array($intent) || ! array_key_exists('payment_method', $intent)) {
            return null;
        }
        $method = $intent['payment_method'];
        if (StripeStatus::isObject($method)) {
            $id = Json::text($method, '/id');
        } else {
            $id = is_string($method) ? $method : null;
        }
        if ($id === null) {
            return null;
        }
        $card = new CardToken($id, providerCustomer: $customer);
        $details = is_array($method) ? ($method['card'] ?? null) : null;
        if ($details !== null) {
            $card->lastFour = Json::text($details, '/last4');
            $card->brand = Json::text($details, '/brand');
            $month = Json::at($details, '/exp_month');
            $card->expiryMonth = is_int($month) && $month >= 0 && $month <= 255 ? $month : null;
            $year = Json::at($details, '/exp_year');
            $card->expiryYear = is_int($year) && $year >= 0 && $year <= 65535 ? $year : null;
        }

        return $card;
    }

    private function intentId(DriverConfig $config, PaymentRef $payment): string
    {
        if ($payment->transactionId !== null && $payment->transactionId !== '') {
            return $payment->transactionId;
        }
        $reference = $payment->requireProviderReference($config->name);
        if (str_starts_with($reference, 'pi_')) {
            return $reference;
        }
        $http = new HttpClient($config);
        $session = $http->ensure($http->get(self::base($config)."/v1/checkout/sessions/{$reference}", self::headers($config)), self::errorFields(...))->body;

        return Json::firstText($session, ['/payment_intent/id', '/payment_intent'])
            ?? throw EgypayException::invalidState($payment->reference, 'without a PaymentIntent yet', 'refunded or captured');
    }

    /**
     * POST a form with an idempotency key; the body, or `provider`.
     *
     * @param  list<array{0: string, 1: string}>  $form
     */
    private function post(DriverConfig $config, string $path, array $form, string $key): mixed
    {
        $http = new HttpClient($config);

        return $http->ensure($http->postForm(self::base($config).$path, self::withKey($config, $key), $form), self::errorFields(...))->body;
    }
}
