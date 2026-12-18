<?php

declare(strict_types=1);

namespace Egypay;

use Egypay\Cards\CardHooks;
use Egypay\Cards\SavedCard;
use Egypay\Cards\SavedCards;
use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutAction;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\AmountPolicy;
use Egypay\Config\Storage;
use Egypay\Events\AmountMismatch;
use Egypay\Events\PaymentAuthorized;
use Egypay\Events\PaymentCancelled;
use Egypay\Events\PaymentExpired;
use Egypay\Events\PaymentFailed;
use Egypay\Events\PaymentNeedsReview;
use Egypay\Events\PaymentRefunded;
use Egypay\Events\PaymentStatusChanged;
use Egypay\Events\PaymentSucceeded;
use Egypay\Events\PaymentVoided;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Overrides\DriverOverrides;
use Egypay\Payments\Applied;
use Egypay\Payments\Availability;
use Egypay\Payments\Outbox;
use Egypay\Payments\ReconcileReport;
use Egypay\Payments\StartedPayment;
use Egypay\Payments\Update;
use Egypay\Payouts\Payouts;
use Egypay\Routing\Country;
use Egypay\Routing\Plan;
use Egypay\Store\Intents;
use Egypay\Store\OutboxEntry;
use Egypay\Store\PaymentRefund;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Source;
use Egypay\Store\Store;
use Egypay\Store\TransactionEvent;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Illuminate\Database\Connection;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Log;
use Throwable;

/**
 * Stored payments over the {@see Egypay} drivers, for one {@see Scope}: checkouts, provider
 * reports applied under row locks, refunds, voids, captures, cancellations, manual marks,
 * reconciliation and the event outbox.
 *
 *     $started = Egypay::payments()->checkout('paymob', CheckoutRequest::make(Money::egp(150_00))->idempotencyKey('order-42'));
 *     return $started->toFrontend();
 */
final class Payments
{
    use Payments\RoutesPayments;

    public function __construct(private readonly Egypay $egypay, private readonly Scope $scope) {}

    /** Payments over the application's manager, in the current scope. */
    public static function current(): self
    {
        /** @var Egypay $egypay */
        $egypay = app(Egypay::class);

        return new self($egypay, Scope::current());
    }

    /** The same payments for another scope. */
    public function scope(Scope $scope): self
    {
        return new self($this->egypay, $scope);
    }

    public function currentScope(): Scope
    {
        return $this->scope;
    }

    /** The owner the scope stands for now. */
    public function owner(): Owner
    {
        return $this->scope->owner();
    }

    public function egypay(): Egypay
    {
        return $this->egypay;
    }

    /** The scope whose connection holds `$owner`'s payment rows. */
    public function storageScope(Owner $owner): Scope
    {
        return $this->egypay->config()->storage === Storage::Scoped ? $owner->scope() : Scope::central();
    }

    /**
     * Run database work for `$owner` on its storage connection.
     *
     * @template T
     *
     * @param  callable(): T  $callback
     * @return T
     */
    public function inStorage(Owner $owner, callable $callback): mixed
    {
        return $this->storageScope($owner)->run($callback);
    }

    private function url(string $kind, string $provider, Owner $owner): string
    {
        $config = $this->egypay->config();
        $url = rtrim($config->appUrl, '/')."/{$config->prefix}/{$kind}/{$provider}";
        $tenant = $owner->tenantId();

        return $tenant === null ? $url : "{$url}/{$tenant}";
    }

    /** The webhook URL for `$provider` in this scope (with the tenant segment for a tenant). */
    public function webhookUrl(string $provider): string
    {
        return $this->url('webhooks', $provider, $this->owner());
    }

    /** The return URL for `$provider` in this scope. */
    public function returnUrl(string $provider): string
    {
        return $this->url('return', $provider, $this->owner());
    }

    /** The driver for config `$name` with `$owner`'s credentials and availability settings. */
    public function driverFor(Owner $owner, string $name): Driver
    {
        $driver = $this->egypay->driverFor($owner, $name);
        // The owner's `egypay.gateways` settings (availability and display), when any.
        $settings = $this->settings($owner);
        if ($settings !== null) {
            $driver->setConfig($settings->apply($driver->config()));
        }
        if (app()->bound(DriverOverrides::class)) {
            /** @var DriverOverrides $overrides */
            $overrides = app(DriverOverrides::class);
            $driver->setConfig($overrides->apply($owner, $driver->config()));
        }

        return $driver;
    }

    private static function cards(): ?CardHooks
    {
        if (! app()->bound(CardHooks::class)) {
            return null;
        }
        /** @var CardHooks $hooks */
        $hooks = app(CardHooks::class);

        return $hooks;
    }

    /** The idempotency fingerprint of a checkout: provider, amount, currency and method kinds. */
    public static function fingerprint(string $provider, CheckoutRequest $request): string
    {
        $methods = array_map(fn (PaymentMethod $method) => $method->kind(), $request->methods);

        return hash('sha256', "{$provider}|{$request->amount->minor}|{$request->amount->currency->code}|".implode(',', $methods));
    }

    // -----------------------------------------------------------------------------------------
    // Checkout

    /**
     * Start a payment with `$provider` and store it.
     *
     * The webhook and return URLs default to egypay's routes. With an idempotency key, a repeat
     * returns the stored checkout without calling the provider (`replayed`), and a key reused for
     * a different provider, amount, currency or method is `idempotency_conflict`. A failed
     * attempt can be retried with the same key; an attempt whose outcome is unknown (a timeout)
     * stays `pending` for reconciliation.
     */
    public function checkout(string $provider, CheckoutRequest $request): StartedPayment
    {
        return $this->start($this->owner(), $provider, $request);
    }

    /**
     * Start a payment and store it; the core of every checkout.
     *
     * @param  array<string, mixed>  $routed  routing columns of a routed attempt
     */
    public function start(Owner $owner, string $provider, CheckoutRequest $request, ?int $intentId = null, ?CardToken $savedCard = null, array $routed = []): StartedPayment
    {
        $request->validate();
        $beneficiary = '';
        if ($request->onBehalfOf !== null) {
            if (! $owner->isCentral() || $request->onBehalfOf === '') {
                throw EgypayException::invalidRequest('only the central application collects on behalf of a tenant');
            }
            TenancyBridge::ensureTenant($request->onBehalfOf);
            $beneficiary = $request->onBehalfOf;
        }
        $driver = $this->driverFor($owner, $provider);
        $kinds = array_map(fn (PaymentMethod $method) => $method->kind(), $request->methods);
        Availability::check($driver, $request->amount, $kinds, $routed === []);
        if (! $driver->circuitClosed()) {
            throw EgypayException::circuitOpen($provider);
        }
        $tenant = $owner->key;
        $fingerprint = self::fingerprint($provider, $request);

        $key = $request->idempotencyKey;
        if ($intentId === null && $key !== null) {
            $existing = $this->inStorage($owner, fn () => Store::findByIdempotencyKey($tenant, $key));
            if ($existing !== null) {
                $started = $this->replay($existing, $fingerprint, $key);
                if ($started !== null) {
                    return $started;
                }
                $this->inStorage($owner, fn () => Store::deleteByIdempotencyKey($tenant, $key));
            }
        }

        $request->webhookUrl ??= $this->url('webhooks', $provider, $owner);
        $request->returnUrl ??= $this->url('return', $provider, $owner);

        // A provider that keeps customers reuses the one it made for this customer.
        $customerId = $request->customer->id;
        $cards = self::cards();
        if ($cards !== null && $customerId !== null && $customerId !== '' && ! array_key_exists('provider_customer', $request->options)) {
            $known = $this->inStorage($owner, fn () => $cards->providerCustomer($tenant, $provider, $customerId));
            if ($known !== null) {
                $request->options['provider_customer'] = $known;
            }
        }
        $metadata = $request->metadata;
        $save = $request->options['save_card'] ?? null;
        if ($save === true || $save === 'true') {
            $metadata['egypay_save_card'] = true;
        }
        $id = $this->inStorage($owner, fn () => Store::insertTransaction(
            tenantId: $tenant,
            provider: $provider,
            driver: $driver->config()->driver,
            reference: $request->reference,
            idempotencyKey: $key,
            fingerprint: $fingerprint,
            amount: $request->amount,
            method: $request->primaryMethod(),
            description: $request->description,
            customer: $request->customer->toArray(),
            metadata: $metadata,
            intentId: $intentId,
            beneficiaryId: $beneficiary,
            routed: $routed,
        ));
        if ($id === null) {
            // Lost a race on the idempotency key, or the reference is taken.
            if ($key !== null) {
                $existing = $this->inStorage($owner, fn () => Store::findByIdempotencyKey($tenant, $key));
                if ($existing !== null && ($started = $this->replay($existing, $fingerprint, $key)) !== null) {
                    return $started;
                }
            }
            throw EgypayException::invalidRequest("payment reference `{$request->reference}` is already used");
        }

        try {
            $checkout = $savedCard !== null ? $driver->chargeSaved($request, $savedCard) : $driver->checkout($request);
        } catch (Throwable $error) {
            $error = EgypayException::from($error);
            $this->recordFailedStart($owner, $id, $error);
            throw $error;
        }

        $settled = $checkout->status === PaymentStatus::Paid || $checkout->status === PaymentStatus::Authorized;
        $created = $checkout->status;
        $outbox = $this->inStorage($owner, fn () => Store::transaction(function () use ($id, $checkout, $created, $settled): Outbox {
            Store::update($id, [
                'provider_reference' => $checkout->providerReference,
                'action' => Json::encode($checkout->action->toArray()),
                'raw_request' => Store::json($checkout->rawRequest),
                'raw_response' => Store::json($checkout->rawResponse),
            ]);
            // A webhook may already have moved the payment on: only a payment still pending
            // takes the creation status.
            if ($created === PaymentStatus::RequiresAction) {
                Store::updateIfStatus($id, PaymentStatus::Pending, ['status' => $created->value]);
            }
            $history = Store::recordEvent($id, null, $settled ? PaymentStatus::Pending : $created, Source::Checkout, null, null, null);
            $outbox = new Outbox;
            $payment = Store::findId($id);
            if ($payment !== null) {
                $outbox->mirror($payment, $history);
            }

            return $outbox;
        }));
        $this->deliver($owner, $outbox);
        if ($settled) {
            // A charge that settled on creation (a saved card): through the same checks and
            // events as a webhook.
            $update = (new Update($created, Source::Checkout))->policy($driver->config()->amountPolicy());
            $update->amount = $checkout->amount;
            $update->providerReference = $checkout->providerReference;
            $payment = $this->apply($owner, $id, $update)->payment;
        } else {
            $payment = $this->inStorage($owner, fn () => Store::findId($id))
                ?? throw EgypayException::notFound("payment `{$request->reference}`");
        }
        Log::info('egypay checkout stored', ['provider' => $provider, 'reference' => $payment->reference, 'status' => $payment->status->value]);

        return new StartedPayment($payment, $checkout);
    }

    /** After a failed create call: a clear refusal fails the attempt; an unknown outcome leaves it pending. */
    private function recordFailedStart(Owner $owner, int $id, EgypayException $error): void
    {
        $message = $error->getMessage();
        $ambiguous = $error->isAmbiguous();
        $this->inStorage($owner, fn () => Store::transaction(function () use ($id, $message, $ambiguous): void {
            if ($ambiguous) {
                Store::update($id, ['last_error' => $message]);
                Store::recordEvent($id, PaymentStatus::Pending, PaymentStatus::Pending, Source::Checkout, null, "outcome unknown, left for reconciliation: {$message}", null);
            } else {
                Store::update($id, ['status' => PaymentStatus::Failed->value, 'failed_at' => Store::now(), 'last_error' => $message]);
                Store::recordEvent($id, PaymentStatus::Pending, PaymentStatus::Failed, Source::Checkout, null, $message, null);
            }
        }));
    }

    /**
     * The stored checkout for a repeated idempotency key; null when the first attempt failed
     * before reaching the provider (the caller deletes it and tries again).
     */
    public function replay(PaymentTransaction $existing, string $fingerprint, string $key): ?StartedPayment
    {
        if ($existing->fingerprint !== $fingerprint) {
            throw EgypayException::idempotencyConflict($key);
        }
        if ($existing->action === null) {
            if ($existing->status === PaymentStatus::Failed) {
                return null;
            }
            throw EgypayException::invalidState(
                $existing->reference,
                $existing->lastError !== null ? 'awaiting the provider\'s confirmation' : 'being created',
                'checked out again',
            );
        }

        return self::startedFrom($existing, $existing->action, true);
    }

    public static function startedFrom(PaymentTransaction $payment, CheckoutAction $action, bool $replayed): StartedPayment
    {
        $checkout = new Checkout(
            $payment->provider,
            $payment->reference,
            $payment->providerReference,
            $payment->status,
            $action,
            $payment->amount,
            $payment->rawRequest,
            $payment->rawResponse,
        );

        return new StartedPayment($payment, $checkout, $replayed);
    }

    // -----------------------------------------------------------------------------------------
    // Reads

    /** A payment of this scope by reference. */
    public function find(string $reference): ?PaymentTransaction
    {
        $owner = $this->owner();

        return $this->inStorage($owner, fn () => Store::find($owner->key, $reference));
    }

    /** A payment of this scope by reference, or `not_found`. */
    public function findOrFail(string $reference): PaymentTransaction
    {
        return $this->find($reference) ?? throw EgypayException::notFound("payment `{$reference}`");
    }

    /** @return list<TransactionEvent> a payment's status history, oldest first */
    public function history(string $reference): array
    {
        $payment = $this->findOrFail($reference);

        return $this->inStorage($payment->owner(), fn () => Store::events($payment->id));
    }

    /** @return list<PaymentRefund> a payment's refunds, oldest first */
    public function refunds(string $reference): array
    {
        $payment = $this->findOrFail($reference);

        return $this->inStorage($payment->owner(), fn () => Store::refunds($payment->id));
    }

    /** @return list<OutboxEntry> a payment's outbox rows, oldest first */
    public function outbox(string $reference): array
    {
        $payment = $this->findOrFail($reference);

        return $this->inStorage($payment->owner(), fn () => Store::outboxFor($payment->id));
    }

    // -----------------------------------------------------------------------------------------
    // Saved cards and payouts

    /** @return list<SavedCard> the active cards saved for `$customer` in this scope, newest first */
    public function savedCards(string $customer): array
    {
        return (new SavedCards($this))->for($customer);
    }

    /** Forget a saved card (its token is erased); `not_found` when it isn't an active card of this scope. */
    public function deleteSavedCard(int $id): void
    {
        (new SavedCards($this))->delete($id);
    }

    /**
     * Charge saved card `$id` on the gateway that saved it, stored like any checkout. The
     * request's customer id must be the card's customer (`invalid_request` otherwise).
     */
    public function chargeSavedCard(int $id, CheckoutRequest $request): StartedPayment
    {
        return (new SavedCards($this))->charge($id, $request);
    }

    /** Stored, idempotent payouts for this scope. */
    public function payouts(): Payouts
    {
        return new Payouts($this);
    }

    // -----------------------------------------------------------------------------------------
    // Provider reports

    /** Ask the provider for the payment's state and apply it (with the amount check). */
    public function sync(string $reference): PaymentTransaction
    {
        return $this->syncPayment($this->findOrFail($reference))->payment;
    }

    /**
     * Store the provider ids a verified webhook carries when the payment has none yet (some
     * providers' inquiries need the id only the callback reveals), and return the payment.
     */
    public function rememberIds(PaymentTransaction $payment, ?string $providerReference, ?string $transactionId): PaymentTransaction
    {
        $values = [];
        if ($payment->providerReference === null && $providerReference !== null && $providerReference !== '') {
            $values['provider_reference'] = $providerReference;
        }
        if ($payment->transactionId === null && $transactionId !== null && $transactionId !== '') {
            $values['transaction_id'] = $transactionId;
        }
        if ($values === []) {
            return $payment;
        }

        return $this->inStorage($payment->owner(), function () use ($payment, $values): PaymentTransaction {
            Store::update($payment->id, $values);

            return Store::findIdOrFail($payment->id);
        });
    }

    /**
     * Inquire with the payment's own gateway (with the owner's credentials, even when the gateway
     * is disabled for new checkouts) and apply the answer.
     */
    public function syncPayment(PaymentTransaction $payment): Applied
    {
        if ($payment->isMirror()) {
            throw EgypayException::invalidState($payment->reference, 'a mirror', 'inquired (it follows the collecting payment)');
        }
        $owner = $payment->owner();
        $driver = $this->driverFor($owner, $payment->provider);
        $inquiry = $driver->inquire($payment->paymentRef());
        if ($inquiry->completion !== null && in_array($inquiry->status, [PaymentStatus::Pending, PaymentStatus::RequiresAction], true)) {
            $completed = $this->completeOnce($owner, $payment, $driver);
            if ($completed !== null) {
                $inquiry = $completed;
            }
        }

        return $this->apply($owner, $payment->id, Update::fromInquiry($inquiry)->policy($driver->config()->amountPolicy()));
    }

    /**
     * The merchant's completion call (a capture of an approved order), at most once: claimed on
     * the attempt, sent outside any transaction, the claim released only when the provider
     * certainly did nothing. Null when this call didn't complete.
     */
    private function completeOnce(Owner $owner, PaymentTransaction $payment, Driver $driver): ?Inquiry
    {
        $id = $payment->id;
        $claimed = $this->inStorage($owner, fn () => Store::transaction(fn () => Payments\IntentClaims::mayComplete($payment) && Store::claimCompletion($id, 120)));
        if (! $claimed) {
            return null;
        }
        try {
            return $driver->complete($payment->paymentRef());
        } catch (Throwable $error) {
            $error = EgypayException::from($error);
            if (! $error->isAmbiguous()) {
                // The provider certainly did nothing: the next sync may try again.
                $this->inStorage($owner, fn () => Store::update($id, ['completion_requested_at' => null]));
            }
            throw $error;
        }
    }

    /**
     * Apply a status report to a stored payment of `$owner`, under a row lock, then deliver the
     * events it wrote to the outbox.
     */
    public function apply(Owner $owner, int $id, Update $update): Applied
    {
        [$applied, $outbox] = $this->inStorage($owner, fn () => Store::transaction(fn () => self::applyLocked($id, $update)));
        $this->deliver($owner, $outbox);

        return $applied;
    }

    // -----------------------------------------------------------------------------------------
    // Refunds

    /**
     * Refund part or all of a paid payment.
     *
     * The refund is reserved first (so concurrent refunds can never exceed what was paid), then
     * sent. The request's refund reference is its idempotency key: a repeat returns the first
     * refund, and a different amount is `idempotency_conflict`. A refund the provider accepted
     * but hasn't finished stays `pending` until {@see completeRefund()}.
     */
    public function refund(string $reference, RefundRequest $request): PaymentRefund
    {
        $payment = $this->findOrFail($reference);
        $owner = $payment->owner();
        if ($payment->isMirror()) {
            throw EgypayException::invalidState($payment->reference, 'a mirror', 'refunded here (refund the collecting payment)');
        }
        if ($request->amount->minor <= 0) {
            throw EgypayException::invalidRequest('a refund amount must be positive');
        }
        if (! $request->amount->currency->equals($payment->amount->currency)) {
            throw EgypayException::invalidRequest("a {$payment->amount->currency->code} payment cannot be refunded in {$request->amount->currency->code}");
        }
        $existing = $this->inStorage($owner, fn () => Store::findRefund($payment->tenantId, $request->refundReference));
        if ($existing !== null) {
            if ($existing->paymentTransactionId !== $payment->id || $existing->amountMinor !== $request->amount->minor) {
                throw EgypayException::idempotencyConflict($request->refundReference);
            }

            return $existing;
        }

        $driver = $this->driverFor($owner, $payment->provider);
        $capabilities = $driver->capabilities();
        if (! $capabilities->supports(Operation::Refund)) {
            throw EgypayException::unsupported($driver->config()->driver, Operation::Refund);
        }
        $partialAllowed = $capabilities->partialRefunds;
        $reserved = $this->inStorage($owner, fn () => Store::transaction(function () use ($payment, $request, $partialAllowed): PaymentRefund {
            $current = Store::lock($payment->id);
            if ($current->status !== PaymentStatus::Paid && $current->status !== PaymentStatus::PartiallyRefunded) {
                throw EgypayException::invalidState($current->reference, $current->status->value, 'refunded');
            }
            $inFlight = 0;
            foreach (Store::refunds($current->id) as $refund) {
                if ($refund->status === 'pending') {
                    $inFlight += $refund->amountMinor;
                }
            }
            $refundable = $current->amount->minor - $current->refunded->minor - $inFlight;
            if ($request->amount->minor > $refundable) {
                throw EgypayException::refundExceedsPaid(
                    $request->amount->toDecimal(),
                    (new Money(max(0, $refundable), $current->amount->currency))->toDecimal(),
                );
            }
            if (! $partialAllowed && $request->amount->minor !== $refundable) {
                throw EgypayException::invalidRequest("`{$current->provider}` only refunds the full remaining amount");
            }

            return Store::insertRefund($current, $request->refundReference, $request->refundReference, $request->amount, $request->reason)
                ?? throw EgypayException::idempotencyConflict($request->refundReference);
        }));

        try {
            $result = $driver->refund($payment->paymentRef(), $request);
        } catch (Throwable $error) {
            $error = EgypayException::from($error);
            // A timeout or an unreadable answer may hide a refund the provider made: the
            // reservation stays pending until `completeRefund` settles it, so a retry can't refund
            // twice. A clear refusal releases it.
            $status = $error->isAmbiguous() ? 'pending' : 'failed';
            $this->inStorage($owner, fn () => Store::updateRefund($reserved->id, ['status' => $status, 'last_error' => $error->getMessage()]));
            throw $error;
        }

        return $this->finishRefund($owner, $reserved, $result->status, $result->providerId, $result->raw);
    }

    /** Record the outcome of a pending refund (for providers that finish refunds later). */
    public function completeRefund(string $refundReference, OperationStatus $status, ?string $providerId = null): PaymentRefund
    {
        $owner = $this->owner();
        $refund = $this->inStorage($owner, fn () => Store::findRefund($owner->key, $refundReference))
            ?? throw EgypayException::notFound("refund `{$refundReference}`");

        return $this->finishRefund($owner, $refund, $status, $providerId, null);
    }

    private function finishRefund(Owner $owner, PaymentRefund $refund, OperationStatus $status, ?string $providerId, mixed $raw): PaymentRefund
    {
        $rawText = Store::json($raw);
        [$refund, $outbox] = $this->inStorage($owner, fn () => Store::transaction(function () use ($refund, $status, $providerId, $rawText, $raw): array {
            $current = Store::lock($refund->paymentTransactionId);
            $find = fn () => Store::findRefund($refund->tenantId, $refund->refundReference)
                ?? throw EgypayException::notFound("refund `{$refund->refundReference}`");
            $stored = $find();
            $outbox = new Outbox;
            if ($stored->status !== 'pending') {
                return [$stored, $outbox];
            }
            $values = [];
            if ($providerId !== null) {
                $values['provider_id'] = $providerId;
            }
            if ($rawText !== null) {
                $values['raw'] = $rawText;
            }
            switch ($status) {
                case OperationStatus::Pending:
                    if ($values !== []) {
                        Store::updateRefund($stored->id, $values);
                    }
                    break;
                case OperationStatus::Failed:
                    Store::updateRefund($stored->id, $values + ['status' => 'failed']);
                    break;
                default:
                    Store::updateRefund($stored->id, $values + ['status' => 'succeeded']);
                    // The refunded total is the larger of what the provider last reported (which
                    // may already include this refund) and the refunds egypay recorded as
                    // succeeded; never their sum.
                    $recorded = 0;
                    foreach (Store::refunds($current->id) as $row) {
                        if ($row->status === 'succeeded') {
                            $recorded += $row->amountMinor;
                        }
                    }
                    $refunded = min(max($current->refunded->minor, $recorded), $current->amount->minor);
                    $next = self::refundStatus($refunded, $current->amount->minor);
                    $moves = $current->status->canTransitionTo($next);
                    $update = ['refunded_minor' => $refunded, 'refunded_at' => Store::now()];
                    if ($moves) {
                        $update['status'] = $next->value;
                    }
                    Store::update($current->id, $update);
                    $note = "refund {$stored->refundReference} of {$stored->amount()->toDecimal()}";
                    $history = Store::recordEvent($current->id, $current->status, $moves ? $next : $current->status, Source::Refund, null, $note, $raw);
                    $outbox->statusChanged(Store::findIdOrFail($current->id), $current->status, Source::Refund, $stored->amount(), $stored->refundReference, $history);
            }

            return [$find(), $outbox];
        }));
        $this->deliver($owner, $outbox);
        if ($refund->status === 'failed') {
            $failed = $this->inStorage($owner, fn (): ?PaymentTransaction => Store::findId($refund->paymentTransactionId));
            $provider = $failed !== null ? $failed->provider : '';

            throw EgypayException::provider($provider, null, null, "refund `{$refund->refundReference}` failed");
        }

        return $refund;
    }

    private static function refundStatus(int $refunded, int $amount): PaymentStatus
    {
        return $refunded >= $amount ? PaymentStatus::Refunded : PaymentStatus::PartiallyRefunded;
    }

    // -----------------------------------------------------------------------------------------
    // Void, capture, cancel, mark

    /**
     * @param  list<PaymentStatus>  $allowed
     * @param  callable(Driver, PaymentTransaction): OperationResult  $call
     */
    private function operate(string $reference, Operation $operation, array $allowed, PaymentStatus $target, Source $source, callable $call): PaymentTransaction
    {
        $payment = $this->findOrFail($reference);
        $verb = match ($operation) {
            Operation::Void => 'voided',
            Operation::Capture => 'captured',
            default => 'cancelled',
        };
        if (! in_array($payment->status, $allowed, true) || $payment->isMirror()) {
            throw EgypayException::invalidState($payment->reference, $payment->isMirror() ? 'a mirror' : $payment->status->value, $verb);
        }
        $owner = $payment->owner();
        $driver = $this->driverFor($owner, $payment->provider);
        $result = $call($driver, $payment);

        return match ($result->status) {
            OperationStatus::Succeeded => $this->apply($owner, $payment->id, (function () use ($target, $source, $result): Update {
                $update = new Update($target, $source);
                $update->payload = $result->raw;

                return $update;
            })())->payment,
            OperationStatus::Pending => $payment,
            default => throw EgypayException::provider($driver->config()->driver, null, null, "the provider did not accept the {$operation->value} request"),
        };
    }

    /** Void an authorised (or same-day paid) payment. */
    public function void(string $reference): PaymentTransaction
    {
        return $this->operate($reference, Operation::Void, [PaymentStatus::Authorized, PaymentStatus::Paid], PaymentStatus::Voided, Source::Void,
            fn (Driver $driver, PaymentTransaction $payment) => $driver->void($payment->paymentRef()));
    }

    /** Capture an authorised payment (null: the full amount). */
    public function capture(string $reference, ?Money $amount = null): PaymentTransaction
    {
        return $this->operate($reference, Operation::Capture, [PaymentStatus::Authorized], PaymentStatus::Paid, Source::Capture,
            fn (Driver $driver, PaymentTransaction $payment) => $driver->capture($payment->paymentRef(), $amount ?? $payment->amount));
    }

    /** Cancel an unpaid payment (an unpaid reference code or order). */
    public function cancel(string $reference): PaymentTransaction
    {
        return $this->operate($reference, Operation::Cancel, [PaymentStatus::Pending, PaymentStatus::RequiresAction], PaymentStatus::Cancelled, Source::Cancel,
            fn (Driver $driver, PaymentTransaction $payment) => $driver->cancel($payment->paymentRef()));
    }

    /** Set a status by hand (an offline settlement, a support decision), following the status machine. */
    public function mark(string $reference, PaymentStatus $status, string $note): PaymentTransaction
    {
        $payment = $this->findOrFail($reference);
        if ($payment->isMirror()) {
            throw EgypayException::invalidState($payment->reference, 'a mirror', 'marked here (mark the collecting payment)');
        }
        if (! $payment->status->canTransitionTo($status)) {
            throw EgypayException::invalidState($payment->reference, $payment->status->value, "marked {$status->value}");
        }
        $update = new Update($status, Source::Manual);
        $update->note = $note;

        return $this->apply($payment->owner(), $payment->id, $update)->payment;
    }

    // -----------------------------------------------------------------------------------------
    // Reconciliation

    /**
     * Inquire open payments of this scope not checked for `$olderThanSeconds` (at most `$limit`,
     * least recently checked first), applying the results. Payments older than
     * `reconcile_max_age_days` are left alone, and so are mirrors. A failed inquiry is reported,
     * not thrown.
     */
    public function reconcile(int $olderThanSeconds, int $limit): ReconcileReport
    {
        $owner = $this->owner();
        $now = Carbon::now();
        $before = $now->copy()->subSeconds($olderThanSeconds);
        $notBefore = $now->copy()->subDays(min($this->egypay->config()->reconcileMaxAgeDays, 36_500));
        $open = $this->inStorage($owner, fn () => Store::staleOpen($before, $notBefore, $limit, $owner->key));
        $report = new ReconcileReport;
        foreach ($open as $payment) {
            $report->checked++;
            try {
                $applied = $this->syncPayment($payment);
                if ($applied->changed) {
                    $report->changed++;
                } else {
                    $this->inStorage($owner, fn () => Store::touch($payment->id));
                }
            } catch (Throwable $error) {
                $this->inStorage($owner, fn () => Store::touch($payment->id));
                $report->failed[] = [$payment->reference, $error->getMessage()];
            }
        }
        // Events whose delivery failed earlier.
        $this->deliverOutbox(60, $limit);

        return $report;
    }

    // -----------------------------------------------------------------------------------------
    // The outbox

    /**
     * Deliver the rows a settlement wrote (failures stay pending for {@see deliverOutbox()}).
     * Inside the caller's transaction on the storage connection they are delivered once it
     * commits, and never when it rolls back (the rollback removes them).
     */
    public function deliver(Owner $owner, Outbox $outbox): void
    {
        if ($outbox->ids() === []) {
            return;
        }
        $deferred = $this->inStorage($owner, function () use ($owner, $outbox): bool {
            $connection = DB::connection();
            if (! $connection instanceof Connection || $connection->transactionLevel() === 0) {
                return false;
            }
            try {
                $connection->afterCommit(fn () => $this->deliverNow($owner, $outbox));
            } catch (Throwable) {
                // No transactions manager: deliver at once, as outside a transaction.
                return false;
            }

            return true;
        });
        if (! $deferred) {
            $this->deliverNow($owner, $outbox);
        }
    }

    private function deliverNow(Owner $owner, Outbox $outbox): void
    {
        foreach ($outbox->ids() as $id) {
            try {
                $this->deliverOne($owner, $id);
            } catch (Throwable $error) {
                Log::error('egypay could not deliver an outbox row', ['owner' => (string) $owner, 'outbox' => $id, 'error' => $error->getMessage()]);
            }
        }
    }

    private function deliverOne(Owner $owner, int $id): bool
    {
        $entry = $this->inStorage($owner, fn () => Store::claimOutbox($id, Outbox::STALE_CLAIM_SECONDS));
        if ($entry === null) {
            return false;
        }
        $error = null;
        try {
            $this->dispatchEntry($entry);
        } catch (Throwable $failure) {
            $error = $failure->getMessage();
        }
        $this->inStorage($owner, fn () => Store::finishOutbox($id, $error, Outbox::MAX_ATTEMPTS));
        if ($error !== null) {
            Log::warning('egypay outbox delivery failed; it will be retried', ['outbox' => $id, 'kind' => $entry->kind, 'error' => $error]);
        }

        return $error === null;
    }

    private function dispatchEntry(OutboxEntry $entry): void
    {
        $owner = Owner::fromKey($entry->tenantId);
        $payload = Json::tryDecode($entry->payload);
        $payload = is_array($payload) ? $payload : [];
        $text = fn (string $key): ?string => is_string($payload[$key] ?? null) ? $payload[$key] : null;
        $payment = $this->inStorage($owner, fn () => Store::findId($entry->paymentTransactionId))
            ?? throw EgypayException::notFound("payment #{$entry->paymentTransactionId}");
        $events = [];
        switch ($entry->kind) {
            case 'status_changed':
                $from = PaymentStatus::tryFrom((string) $text('from')) ?? $payment->status;
                $to = PaymentStatus::tryFrom((string) $text('to'));
                if ($to !== null) {
                    // The event describes this change, even if the payment moved on since.
                    $payment->status = $to;
                }
                $source = Source::tryFrom((string) $text('source')) ?? Source::Manual;
                $minor = $payload['refunded_minor'] ?? null;
                $refunded = is_int($minor) ? new Money($minor, $payment->amount->currency) : null;
                $refundReference = $text('refund_reference');
                $refund = $refundReference === null ? null : $this->inStorage($owner, fn () => Store::findRefund($entry->tenantId, $refundReference));
                $events = self::statusEvents($payment, $from, $source, $refunded, $refund);
                break;
            case 'amount_mismatch':
                $minor = $payload['received_minor'] ?? null;
                $code = $text('received_currency');
                $received = is_int($minor) && $code !== null ? new Money($minor, Currency::of($code)) : null;
                $events[] = new AmountMismatch(
                    $payment,
                    $payment->amount,
                    $received,
                    PaymentStatus::tryFrom((string) $text('reported_status')) ?? PaymentStatus::Pending,
                    Source::tryFrom((string) $text('source')) ?? Source::Webhook,
                );
                break;
            case 'needs_review':
                $events[] = new PaymentNeedsReview($payment, (string) $text('reason'));
                break;
            case 'mirror':
                $this->syncMirror($payment);

                return;
            default:
                Log::warning('egypay skipped an unknown outbox row', ['kind' => $entry->kind]);

                return;
        }
        $first = $owner->scope()->run(function () use ($events): ?string {
            $first = null;
            foreach ($events as $event) {
                try {
                    Event::dispatch($event);
                } catch (Throwable $error) {
                    Log::error('an egypay event listener failed', ['event' => $event::class, 'error' => $error->getMessage()]);
                    $first ??= $error->getMessage();
                }
            }

            return $first;
        });
        if ($first !== null) {
            throw EgypayException::framework("an event listener failed: {$first}");
        }
    }

    /** @return list<object> the events of a status change: the specific one, then `PaymentStatusChanged` when the status moved */
    private static function statusEvents(PaymentTransaction $payment, PaymentStatus $from, Source $source, ?Money $refunded, ?PaymentRefund $refund): array
    {
        $to = $payment->status;
        $specific = match ($to) {
            PaymentStatus::Paid => new PaymentSucceeded($payment),
            PaymentStatus::Authorized => new PaymentAuthorized($payment),
            PaymentStatus::Failed => new PaymentFailed($payment),
            PaymentStatus::Expired => new PaymentExpired($payment),
            PaymentStatus::Cancelled => new PaymentCancelled($payment),
            PaymentStatus::Voided => new PaymentVoided($payment),
            PaymentStatus::Refunded, PaymentStatus::PartiallyRefunded => new PaymentRefunded($payment, $refunded, $refund),
            PaymentStatus::Pending, PaymentStatus::RequiresAction => null,
        };
        $events = $specific === null ? [] : [$specific];
        if ($from !== $to) {
            $events[] = new PaymentStatusChanged($payment, $from, $to, $source);
        }

        return $events;
    }

    /** Sync a payment the central application collected into the beneficiary tenant's payments. */
    private function syncMirror(PaymentTransaction $central): void
    {
        if ($central->beneficiaryId === '') {
            return;
        }
        $tenant = Owner::tenant($central->beneficiaryId);
        $tenantId = $central->beneficiaryId;
        $mirrorId = $this->inStorage($tenant, function () use ($tenantId, $central): int {
            if (Store::findMirror($tenantId, $central->reference) === null) {
                Store::insertMirror($tenantId, $central);
            }

            return (Store::findMirror($tenantId, $central->reference)
                ?? throw EgypayException::notFound("mirror of `{$central->reference}`"))->id;
        });
        $update = new Update($central->status, Source::Mirror);
        $update->refunded = $central->refunded;
        $update->transactionId = $central->transactionId;
        $update->providerReference = $central->providerReference;
        $update->method = $central->method;
        $update->note = "collected by the central application as {$central->reference}";
        $this->apply($tenant, $mirrorId, $update);
    }

    /**
     * Deliver outbox rows of this scope still undelivered after `$olderThanSeconds` (a listener
     * failed, or the process died between commit and delivery).
     *
     * @return array{0: int, 1: int} (rows tried, rows delivered)
     */
    public function deliverOutbox(int $olderThanSeconds, int $limit): array
    {
        $owner = $this->owner();
        $before = Carbon::now()->subSeconds($olderThanSeconds);
        $rows = $this->inStorage($owner, fn () => Store::pendingOutbox($owner->key, $before, $limit));
        $delivered = 0;
        foreach ($rows as $row) {
            try {
                if ($this->deliverOne($owner, $row->id)) {
                    $delivered++;
                }
            } catch (Throwable) {
                // Reported by deliverOne's log; the row stays pending.
            }
        }

        return [count($rows), $delivered];
    }

    // -----------------------------------------------------------------------------------------
    // Applying a report under the row lock

    /** The amount check: what a provider reports must match what was stored before anything settles. */
    private static function amountProblem(PaymentTransaction $current, Update $update, bool $settles): ?string
    {
        if (! $settles) {
            return null;
        }
        $checked = in_array($update->source, [Source::Webhook, Source::Inquiry, Source::Checkout], true);
        $amount = $update->amount;
        if ($amount === null) {
            return $checked ? "amount missing: the provider reported {$update->status->value} without an amount" : null;
        }
        $ok = $amount->currency->equals($current->amount->currency) && match ($update->policy) {
            AmountPolicy::Exact => $amount->minor === $current->amount->minor,
            AmountPolicy::AtLeast => $amount->minor >= $current->amount->minor,
        };
        if ($ok) {
            return null;
        }
        $atLeast = $update->policy === AmountPolicy::AtLeast ? 'at least ' : '';

        return "amount mismatch: expected {$atLeast}{$current->amount->toDecimal()} {$current->amount->currency->code}, "
            ."provider reported {$amount->toDecimal()} {$amount->currency->code} as {$update->status->value}";
    }

    private static function timestampColumn(PaymentStatus $status): ?string
    {
        return match ($status) {
            PaymentStatus::Authorized => 'authorized_at',
            PaymentStatus::Paid => 'paid_at',
            PaymentStatus::Failed => 'failed_at',
            PaymentStatus::Refunded, PaymentStatus::PartiallyRefunded => 'refunded_at',
            PaymentStatus::Voided => 'voided_at',
            PaymentStatus::Expired => 'expired_at',
            PaymentStatus::Cancelled => 'cancelled_at',
            PaymentStatus::Pending, PaymentStatus::RequiresAction => null,
        };
    }

    /** @return array{0: Applied, 1: Outbox} */
    private static function applyLocked(int $id, Update $update): array
    {
        $outbox = new Outbox;
        $current = Store::lock($id);

        // Settling needs the provider's amount and currency to match the stored ones. A report of
        // a payment without an amount settles nothing either.
        $settles = ($update->status === PaymentStatus::Paid || $update->status === PaymentStatus::Authorized)
            && $current->status->canTransitionTo($update->status);
        $problem = self::amountProblem($current, $update, $settles);
        if ($problem !== null) {
            Log::warning($problem, ['reference' => $current->reference, 'provider' => $current->provider]);
            Store::update($id, ['last_error' => $problem]);
            $history = Store::recordEvent($id, $current->status, $current->status, $update->source, $update->rawStatus, $problem, $update->payload);
            $payment = Store::findIdOrFail($id);
            $outbox->mismatch($payment, $update, $history);

            return [new Applied($payment, false, true), $outbox];
        }

        $values = [];
        if ($current->providerReference === null && $update->providerReference !== null && $update->providerReference !== '') {
            $values['provider_reference'] = $update->providerReference;
        }
        $transactionId = $update->transactionId;
        if ($transactionId !== null && $transactionId !== '' && $current->transactionId !== $transactionId
            && ($current->transactionId === null
                || (($update->status === PaymentStatus::Paid || $update->status === PaymentStatus::Authorized) && ! $current->status->isPaid()))) {
            $values['transaction_id'] = $transactionId;
        }

        // Refund totals reported by the provider (refunds made outside egypay, or inquiries).
        $target = $update->status;
        $refunded = $current->refunded->minor;
        $reported = $update->refunded;
        if ($reported !== null && $reported->currency->equals($current->amount->currency) && $reported->minor > $current->refunded->minor) {
            $refunded = min($reported->minor, $current->amount->minor);
        } elseif ($update->status === PaymentStatus::Refunded) {
            if ($current->refunded->minor === 0) {
                // Refunded outside egypay with no total reported: the provider says all of it.
                $refunded = $current->amount->minor;
            } else {
                // Some providers flag any refund as "refunded": the stored total stands.
                $target = self::refundStatus($current->refunded->minor, $current->amount->minor);
            }
        }
        $refundDelta = $refunded - $current->refunded->minor;
        $refundProgress = $refundDelta > 0 && ($current->status->isPaid() || $update->status->isPaid());
        if ($refundProgress) {
            $target = self::refundStatus($refunded, $current->amount->minor);
            $values['refunded_minor'] = $refunded;
            $values['refunded_at'] = Store::now();
        }

        $transition = $current->status->canTransitionTo($target);
        $review = null;
        if ($transition) {
            $values['status'] = $target->value;
            $column = self::timestampColumn($target);
            if ($column !== null && $column !== 'refunded_at') {
                $values[$column] = Store::now();
            }
            if ($update->method !== null) {
                $values['method'] = Json::encode($update->method->toArray());
            }
            if ($settles && $update->amount !== null) {
                $values['paid_minor'] = $update->amount->minor;
            }
            if ($target === PaymentStatus::Paid && in_array($current->status, [PaymentStatus::Failed, PaymentStatus::Expired, PaymentStatus::Cancelled], true)) {
                $review = "paid after it was {$current->status->value}: the customer may have paid twice";
            }
        }
        $touched = $values !== [];
        if ($touched && $update->rawStatus !== null) {
            $values['raw_status'] = $update->rawStatus;
        }
        if ($touched && ! Store::updateIfStatus($id, $current->status, $values)) {
            // Another writer changed the status between the read and this write: the change it
            // made stands, this report is a no-op.
            return [new Applied(Store::findIdOrFail($id), false, false), $outbox];
        }

        // What the provider reports about the payer and the settlement, kept once.
        $extra = [];
        $country = $update->payerCountry === null ? null : Country::normalize($update->payerCountry);
        if ($current->payerCountry === null && $country !== null) {
            $extra['payer_country'] = $country;
        }
        if ($current->settled === null && $update->settled !== null) {
            $extra['settled_minor'] = $update->settled->minor;
            $extra['settled_currency'] = $update->settled->currency->code;
        }
        if ($current->customerPaid === null && $update->customerPaid !== null) {
            $extra['customer_paid_minor'] = $update->customerPaid->minor;
            $extra['customer_paid_currency'] = $update->customerPaid->currency->code;
        }
        if ($extra !== []) {
            Store::update($id, $extra);
        }
        // A route chosen for the customer's country, paid with a card from another one.
        $mismatch = self::countryMismatch($current, $country, $transition && $target === PaymentStatus::Paid);
        if ($mismatch !== null) {
            $review = $review === null ? $mismatch : "{$review}; {$mismatch}";
        }
        // The intent of a paid attempt: the first paid attempt pays it; a second is a double payment.
        $review = Payments\IntentClaims::claim($current, $transition, $target, $review);
        if ($review !== null) {
            Store::flagReview($id, $review);
        }

        $history = null;
        if ($transition || $refundProgress) {
            $note = $update->note !== null && $review !== null ? "{$update->note}; {$review}" : ($update->note ?? $review);
            $history = Store::recordEvent($id, $current->status, $transition ? $target : $current->status, $update->source, $update->rawStatus, $note, $update->payload);
        }
        $payment = Store::findIdOrFail($id);
        // A card reported for a paid payment: kept once per token.
        $cards = self::cards();
        if ($cards !== null && $target === PaymentStatus::Paid && $payment->status === PaymentStatus::Paid && $update->card !== null) {
            $cards->remember($payment, $update->card);
        }
        if ($history !== null) {
            $amount = $refundDelta > 0 ? new Money($refundDelta, $current->amount->currency) : null;
            $outbox->statusChanged($payment, $current->status, $update->source, $amount, null, $history);
            if ($review !== null) {
                $outbox->review($payment, $review, $history);
            }
        } elseif ($review !== null) {
            // Flagged without a status change (the payer's country arrived after the settlement):
            // the history records why, and the review event is announced.
            $note = Store::recordEvent($id, $current->status, $current->status, $update->source, $update->rawStatus, $review, $update->payload);
            $outbox->review($payment, $review, $note);
        }

        return [new Applied($payment, $transition, false), $outbox];
    }

    /**
     * `country_mismatch: routed X, card Y` when the attempt's intent was routed for the customer's
     * country (a country-sensitive plan) and the payer turns out to be from another one. Checked
     * on the transition to paid (with the reported country, or one an earlier report stored), and
     * when the country first arrives for an already-paid attempt (a webhook settled it and the
     * follow-up inquiry reported the card).
     */
    private static function countryMismatch(PaymentTransaction $current, ?string $reported, bool $toPaid): ?string
    {
        $paidFrom = match (true) {
            $toPaid => $reported ?? $current->payerCountry,
            $current->status->isPaid() && $current->payerCountry === null => $reported,
            default => null,
        };
        if ($paidFrom === null || $current->intentId === null) {
            return null;
        }
        $decision = Intents::findId($current->intentId)?->routingDecision;
        if ($decision === null) {
            return null;
        }
        try {
            $plan = Plan::fromJson($decision);
        } catch (EgypayException) {
            return null;
        }
        $routed = $plan->country->value;
        if (! $plan->countrySensitive || $routed === null || $routed === $paidFrom) {
            return null;
        }

        return "country_mismatch: routed {$routed}, card {$paidFrom}";
    }
}
