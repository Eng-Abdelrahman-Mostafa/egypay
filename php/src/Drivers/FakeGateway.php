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
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Operation;
use Egypay\OperationStatus;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Egypay\WebhookKind;
use PHPUnit\Framework\Assert;

/**
 * The fake driver, for application tests: no network, scripted outcomes, signed webhooks and
 * recorded calls. State lives in the instance: register one instance with the manager and keep
 * a handle on it in the test.
 *
 * ```php
 * $fake = new FakeGateway;
 * $checkout = $fake->checkoutWith(FakeGateway::config(), (new CheckoutRequest(Money::egp(10_000)))->reference('pay_1'));
 * $checkout->link(); // https://fake.egypay.test/checkout/pay_1
 * $fake->setStatus('pay_1', PaymentStatus::Paid);
 * $fake->assertCheckoutCount(1);
 * ```
 */
class FakeGateway extends AbstractGateway
{
    /** The header carrying the fake webhook signature. */
    public const SIGNATURE_HEADER = 'x-egypay-fake-signature';

    /** The secret {@see FakeGateway::config()} uses. */
    public const TEST_SECRET = 'egypay-fake-webhook-secret';

    /** @var array<string, PaymentStatus> */
    private array $statuses = [];

    /** @var array<string, Money> */
    private array $amounts = [];

    /** @var list<CheckoutRequest> */
    private array $checkouts = [];

    /** @var list<array{0: string, 1: Money}> */
    private array $refunds = [];

    /** @var list<string> */
    private array $voids = [];

    /** @var list<string> */
    private array $inquiries = [];

    private ?EgypayException $failNext = null;

    private ?EgypayException $failCheckouts = null;

    /** @var array<string, CardToken> */
    private array $cards = [];

    /** @var list<array{0: string, 1: string}> */
    private array $savedCardCharges = [];

    /** A config for the fake with the {@see TEST_SECRET}. */
    public static function config(): DriverConfig
    {
        return (new DriverConfig('fake', 'fake'))->credential('secret', self::TEST_SECRET);
    }

    /** Make inquiries for `reference` return `status`. */
    public function setStatus(string $reference, PaymentStatus $status): void
    {
        $this->statuses[$reference] = $status;
    }

    /** Make inquiries report `amount` for `reference` (defaults to the checkout amount). */
    public function setAmount(string $reference, Money $amount): void
    {
        $this->amounts[$reference] = $amount;
    }

    /** Make the next call fail with `error`. */
    public function failNext(EgypayException $error): void
    {
        $this->failNext = $error;
    }

    /**
     * Make every checkout fail with `error` until {@see clearCheckoutFailures()} (a gateway that
     * is down or refusing). Inquiries keep working.
     */
    public function failCheckouts(EgypayException $error): void
    {
        $this->failCheckouts = $error;
    }

    /** Let checkouts succeed again. */
    public function clearCheckoutFailures(): void
    {
        $this->failCheckouts = null;
    }

    /** @return list<array{0: string, 1: string}> the saved-card charges received, as `[reference, token]` */
    public function savedCardCharges(): array
    {
        return $this->savedCardCharges;
    }

    /** The token the fake saves for a checkout asked to save the card (option `save_card`). */
    public static function tokenFor(string $reference): string
    {
        return "tok_{$reference}";
    }

    /** Start a checkout without going through a manager. */
    public function checkoutWith(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        return $this->checkout($config, $request);
    }

    /**
     * Record a refund as if the provider made it without egypay hearing back (a timed-out call,
     * the provider's dashboard): inquiries report it from now on.
     */
    public function recordRefund(string $reference, Money $amount): void
    {
        $this->refunds[] = [$reference, $amount];
    }

    /** @return list<CheckoutRequest> the checkout requests received */
    public function checkouts(): array
    {
        return $this->checkouts;
    }

    /** @return list<array{0: string, 1: Money}> the refunds received, as `[reference, amount]` */
    public function refunds(): array
    {
        return $this->refunds;
    }

    /** @return list<string> the references voided */
    public function voids(): array
    {
        return $this->voids;
    }

    /** @return list<string> the references inquired */
    public function inquiries(): array
    {
        return $this->inquiries;
    }

    /** Assert how many checkouts were started. */
    public function assertCheckoutCount(int $expected): void
    {
        $actual = count($this->checkouts);
        self::assert($actual === $expected, "expected {$expected} fake checkouts, got {$actual}");
    }

    /** Assert that a refund of `amount` was sent for `reference`. */
    public function assertRefunded(string $reference, Money $amount): void
    {
        $found = false;
        foreach ($this->refunds as [$refunded, $money]) {
            if ($refunded === $reference && $money->equals($amount)) {
                $found = true;
                break;
            }
        }
        $refunds = implode(', ', array_map(fn (array $refund) => "{$refund[0]}: {$refund[1]}", $this->refunds));
        self::assert($found, "no fake refund of {$amount} for {$reference}; refunds: [{$refunds}]");
    }

    /**
     * A signed webhook request for the fake driver (signed with `secret`).
     *
     * @param  array<string, mixed>|\stdClass  $payload
     */
    public static function webhook(string $secret, array|\stdClass $payload): IncomingRequest
    {
        $body = Json::encode($payload);

        return IncomingRequest::post($body)
            ->header('content-type', 'application/json')
            ->header(self::SIGNATURE_HEADER, Signature::hmacSha256Hex($secret, $body));
    }

    /** A signed "paid" webhook for `reference` and `amount`, with the {@see TEST_SECRET}. */
    public static function paidWebhook(string $reference, Money $amount): IncomingRequest
    {
        return self::webhook(self::TEST_SECRET, [
            'amount_minor' => $amount->minor,
            'currency' => $amount->currency->code,
            'event_id' => "evt_{$reference}_paid",
            'reference' => $reference,
            'status' => 'paid',
            'transaction_id' => "txn_{$reference}",
        ]);
    }

    public function name(): string
    {
        return 'fake';
    }

    public function configKeys(): ConfigKeys
    {
        return new ConfigKeys(['secret'], [], ['secret']);
    }

    public function capabilities(): Capabilities
    {
        return new Capabilities(
            [
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Void,
                Operation::Capture,
                Operation::Cancel,
                Operation::Webhook,
                Operation::Return,
                Operation::ChargeSavedCard,
            ],
            ['card', 'wallet', 'fawry_reference', 'kiosk', 'bnpl', 'meeza'],
            signatureCoversOutcome: true,
            signedTimestamp: false,
            partialRefunds: true,
        );
    }

    public function checkout(DriverConfig $config, CheckoutRequest $request): Checkout
    {
        $request->validate();
        if ($this->failCheckouts !== null) {
            throw $this->failCheckouts;
        }
        $this->takeFailure();
        $this->checkouts[] = clone $request;
        $save = $request->options['save_card'] ?? null;
        if ($save === true || $save === 'true') {
            $this->cards[$request->reference] = new CardToken(self::tokenFor($request->reference), '4242', 'visa');
        }
        $this->amounts[$request->reference] ??= $request->amount;

        $method = $request->primaryMethod();
        $action = $method !== null && $method->isReferenceCode()
            ? CheckoutAction::referenceCode(
                sprintf('9%08d', strlen($request->reference) * 1_000 + 7),
                $method->type === 'kiosk' ? 'kiosk' : 'fawry',
            )
            : CheckoutAction::redirect("https://fake.egypay.test/checkout/{$request->reference}");

        return new Checkout(
            $config->name,
            $request->reference,
            "fake_{$request->reference}",
            PaymentStatus::Pending,
            $action,
            $request->amount,
            $request->toArray(),
            ['id' => "fake_{$request->reference}"],
        );
    }

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $this->takeFailure();
        $this->inquiries[] = $payment->reference;
        $status = $this->statuses[$payment->reference] ?? PaymentStatus::Pending;
        $amount = $this->amounts[$payment->reference] ?? $payment->amount;
        // Refunds the fake made show in its answers, as a provider's would.
        $refunded = 0;
        foreach ($this->refunds as [$reference, $money]) {
            if ($reference === $payment->reference) {
                $refunded += $money->minor;
            }
        }
        if ($refunded > 0 && $status->isPaid()) {
            $status = $refunded >= $amount->minor ? PaymentStatus::Refunded : PaymentStatus::PartiallyRefunded;
        }

        return new Inquiry(
            $status,
            $status->value,
            reference: $payment->reference,
            providerReference: "fake_{$payment->reference}",
            transactionId: "txn_{$payment->reference}",
            amount: $amount,
            refunded: $refunded > 0 ? new Money($refunded, $amount->currency) : null,
            card: $status->isPaid() ? ($this->cards[$payment->reference] ?? null) : null,
            raw: ['status' => $status->value],
        );
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        $this->takeFailure();
        if (! str_starts_with($token, 'tok_')) {
            throw EgypayException::provider($config->name, 422, 'invalid_token', 'unknown card token');
        }
        $this->savedCardCharges[] = [$request->reference, $token];
        $this->checkouts[] = clone $request;
        $this->amounts[$request->reference] = $request->amount;
        $this->statuses[$request->reference] = PaymentStatus::Paid;

        return new Checkout(
            $config->name,
            $request->reference,
            "fake_{$request->reference}",
            PaymentStatus::Paid,
            CheckoutAction::awaitApproval('saved_card'),
            $request->amount,
            ['reference' => $request->reference, 'token' => '[redacted]'],
            ['status' => 'paid'],
        );
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $this->takeFailure();
        $this->refunds[] = [$payment->reference, $request->amount];

        return new OperationResult(OperationStatus::Succeeded, "fake_refund_{$request->refundReference}", $request->amount, ['refunded' => $request->amount->minor]);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $this->takeFailure();
        $this->voids[] = $payment->reference;

        return new OperationResult(OperationStatus::Succeeded, "fake_void_{$payment->reference}", $payment->amount, ['voided' => true]);
    }

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult
    {
        $this->takeFailure();

        return new OperationResult(OperationStatus::Succeeded, "fake_capture_{$payment->reference}", $amount, ['captured' => $amount->minor]);
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $this->takeFailure();
        $this->setStatus($payment->reference, PaymentStatus::Cancelled);

        return new OperationResult(OperationStatus::Succeeded, null, $payment->amount, ['cancelled' => true]);
    }

    public function parseWebhook(DriverConfig $config, IncomingRequest $request): WebhookEvent
    {
        $secret = $config->secret('secret');
        $signature = $request->headerValue(self::SIGNATURE_HEADER) ?? throw EgypayException::missingSignature($config->name);
        if (! Signature::hexEq(Signature::hmacSha256Hex($secret, $request->body), $signature)) {
            throw EgypayException::invalidSignature($config->name);
        }
        $payload = $request->json($config->name);
        $field = function (string $key) use ($payload): ?string {
            $value = is_array($payload) && ! array_is_list($payload) ? ($payload[$key] ?? null) : null;

            return is_string($value) ? $value : null;
        };
        $status = PaymentStatus::parse($field('status') ?? throw EgypayException::decode($config->name, '`status` is missing'));
        $code = $field('currency');
        $currency = $code !== null ? Currency::of($code) : Currency::egp();
        $minor = is_array($payload) ? ($payload['amount_minor'] ?? null) : null;
        $reference = $field('reference');
        $token = $field('card_token');

        return new WebhookEvent(
            $config->name,
            $status,
            $status->value,
            $field('event_id') ?? Signature::sha256Hex($request->body),
            kind: match ($field('kind')) {
                'refund' => WebhookKind::Refund,
                'void' => WebhookKind::Void,
                default => WebhookKind::Payment,
            },
            reference: $reference,
            providerReference: $reference !== null ? "fake_{$reference}" : null,
            transactionId: $field('transaction_id'),
            amount: is_int($minor) ? new Money($minor, $currency) : null,
            card: $token !== null ? new CardToken($token, $field('card_last_four'), $field('card_brand')) : null,
            raw: Redactor::value($payload, $config->secretValues()),
        );
    }

    public function verifyReturn(DriverConfig $config, IncomingRequest $request): ReturnOutcome
    {
        return new ReturnOutcome($request->fields()['reference'] ?? null, null, false);
    }

    private function takeFailure(): void
    {
        $error = $this->failNext;
        if ($error !== null) {
            $this->failNext = null;

            throw $error;
        }
    }

    private static function assert(bool $condition, string $message): void
    {
        if (class_exists(Assert::class)) {
            Assert::assertTrue($condition, $message);

            return;
        }
        if (! $condition) {
            throw new \AssertionError($message);
        }
    }
}
