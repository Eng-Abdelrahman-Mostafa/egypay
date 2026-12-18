<?php

declare(strict_types=1);

namespace Egypay\Webhooks;

use Egypay\Cards\CardHooks;
use Egypay\Events\PaymentDisputed;
use Egypay\Events\WebhookReceived;
use Egypay\Events\WebhookRejected;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\WebhookAck;
use Egypay\Gateway\WebhookEvent;
use Egypay\Jobs\ProcessWebhook;
use Egypay\Operation;
use Egypay\Payments;
use Egypay\Payments\Update;
use Egypay\PaymentStatus;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Source;
use Egypay\Store\Store;
use Egypay\Store\WebhookReceipt;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Egypay\WebhookKind;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Log;
use Throwable;

/**
 * The webhook pipeline.
 *
 * 1. Resolve the driver and the URL owner's credentials (unknown driver: 404; missing
 *    credentials: 401). A gateway disabled for new checkouts still verifies.
 * 2. Verify the signature over the raw bytes and normalise the event (missing or bad: 401).
 *    Nothing is looked up or stored for an unverified request, and it is never queued.
 * 3. Reject a signed timestamp older than the tolerance, when one is configured.
 * 4. Store a receipt under the unique (provider, owner, event key); a repeat of an event already
 *    processed is acknowledged without processing it again.
 * 5. Claim the receipt: of concurrent deliveries exactly one processes it.
 * 6. Process now, or in {@see ProcessWebhook} when queued: find the payment by the event's signed
 *    identifiers within the owner and provider (never a mirror), confirm with an inquiry when
 *    the signature doesn't cover the outcome, then apply it under a row lock.
 * 7. Answer with the driver's acknowledgement. A processing failure answers 500 so the provider
 *    retries, and leaves the receipt `failed` for `egypay:webhooks:retry`.
 */
final class Webhooks
{
    private const STALE_CLAIM_SECONDS = 300;

    public function __construct(private readonly Payments $payments) {}

    /** Handle a webhook for `$provider` in the payments' scope. */
    public function handle(string $provider, IncomingRequest $request): WebhookResponse
    {
        $owner = $this->payments->owner();
        try {
            [$ack, $event] = $this->verify($owner, $provider, $request);
        } catch (Throwable $error) {
            return $this->reject($owner, $provider, EgypayException::from($error));
        }

        return $this->receive($owner, $provider, 'route', $ack, $event);
    }

    /**
     * Handle a request to the single callback URL: the provider is the one gateway whose
     * signature verifies (never guessed from the payload's shape).
     */
    public function handleAny(IncomingRequest $request): WebhookResponse
    {
        $owner = $this->payments->owner();
        $config = $this->payments->egypay()->config();
        $candidates = $config->callbackGateways !== [] ? $config->callbackGateways : array_keys($config->drivers);
        $verified = [];
        foreach ($candidates as $name) {
            // The pre-filter only skips work; acceptance still needs a verified signature.
            try {
                if (! $this->payments->driverFor($owner, $name)->claimsWebhook($request)) {
                    continue;
                }
                $verified[] = [$name, $this->verify($owner, $name, $request)];
            } catch (Throwable) {
                continue;
            }
        }
        if (count($verified) === 1) {
            [$name, [$ack, $event]] = $verified[0];

            return $this->receive($owner, $name, 'callback', $ack, $event);
        }

        return $this->reject($owner, '', EgypayException::invalidSignature(count($verified) > 1 ? 'several gateways (ambiguous)' : 'no gateway'));
    }

    /** @return array{0: WebhookAck, 1: WebhookEvent} */
    private function verify(Owner $owner, string $provider, IncomingRequest $request): array
    {
        $driver = $this->payments->driverFor($owner, $provider);
        $event = $driver->verifyWebhook($request);
        $tolerance = $driver->webhookTolerance($this->payments->egypay()->config()->webhookTolerance);
        if ($tolerance > 0 && $event->signedAt !== null && abs(Carbon::now()->getTimestamp() - $event->signedAt) > $tolerance) {
            throw EgypayException::staleCallback($driver->config()->driver);
        }

        return [$driver->webhookAck(), $event];
    }

    private function reject(Owner $owner, string $provider, EgypayException $error): WebhookResponse
    {
        $status = $error->webhookStatus();
        $reason = match ($error->errorCode) {
            'unknown_driver' => 'unknown payment driver',
            'not_configured' => 'payment driver not configured',
            'missing_signature' => 'missing signature',
            'invalid_signature' => 'invalid signature',
            'stale_callback' => 'stale callback',
            default => $error->getMessage(),
        };
        Log::warning('egypay webhook rejected', ['provider' => $provider, 'tenant' => $owner->key, 'status' => $status, 'reason' => $reason]);
        self::dispatchIn($owner, new WebhookRejected($provider, $owner->key, $reason, $status));

        return new WebhookResponse($status, 'application/json', Json::encode(['error' => $reason]), WebhookOutcome::rejected($reason));
    }

    /** Dispatch an event in the owner's scope; a listener failure is logged, never thrown. */
    private static function dispatchIn(Owner $owner, object $event): void
    {
        try {
            $owner->scope()->run(fn () => Event::dispatch($event));
        } catch (Throwable $error) {
            Log::error('an egypay event listener failed', ['event' => $event::class, 'error' => $error->getMessage()]);
        }
    }

    private static function failed(string $message): WebhookResponse
    {
        return new WebhookResponse(500, 'application/json', '{"error":"processing failed"}', WebhookOutcome::failed($message));
    }

    private function receive(Owner $owner, string $provider, string $format, WebhookAck $ack, WebhookEvent $event): WebhookResponse
    {
        $respond = fn (WebhookOutcome $outcome) => new WebhookResponse($ack->status, $ack->contentType, $ack->body, $outcome);
        $tenant = $owner->key;
        try {
            [$fresh, $receipt] = $this->payments->inStorage($owner, function () use ($tenant, $provider, $event, $format): array {
                $fresh = Store::insertReceipt($tenant, $provider, $event, $format);
                $receipt = Store::findReceipt($tenant, $provider, $event->eventKey)
                    ?? throw EgypayException::notFound('webhook receipt');

                return [$fresh, $receipt];
            });
        } catch (Throwable $error) {
            Log::error('egypay could not store a webhook receipt', ['provider' => $provider, 'error' => $error->getMessage()]);

            return self::failed($error->getMessage());
        }
        self::dispatchIn($owner, new WebhookReceived($provider, $tenant, $event, ! $fresh));

        if (! $fresh && in_array($receipt->status, ['processed', 'ignored'], true)) {
            return $respond(WebhookOutcome::duplicate());
        }

        $config = $this->payments->egypay()->config();
        if ($config->webhookQueue) {
            // A repeat of an unprocessed event queues again: the job's claim lets one run.
            try {
                dispatch((new ProcessWebhook($receipt->id, $tenant))->onQueue($config->webhookQueueName));
            } catch (Throwable $error) {
                return self::failed($error->getMessage());
            }

            return $respond(WebhookOutcome::queued());
        }

        try {
            return $respond($this->process($receipt));
        } catch (Throwable $error) {
            return self::failed($error->getMessage());
        }
    }

    /** Process a stored receipt (the queued job's work). */
    public function processReceipt(int $receiptId): WebhookOutcome
    {
        $owner = $this->payments->owner();
        $receipt = $this->payments->inStorage($owner, fn () => Store::findReceiptId($receiptId))
            ?? throw EgypayException::notFound("webhook receipt #{$receiptId}");
        if (in_array($receipt->status, ['processed', 'ignored'], true)) {
            return WebhookOutcome::duplicate();
        }

        return $this->process($receipt);
    }

    private function process(WebhookReceipt $receipt): WebhookOutcome
    {
        $owner = Owner::fromKey($receipt->tenantId);
        $claimed = $this->payments->inStorage($owner, fn () => Store::claimReceipt($receipt->id, self::STALE_CLAIM_SECONDS));
        if (! $claimed) {
            // Another delivery (or worker) is processing it, or already did.
            return WebhookOutcome::duplicate();
        }
        $id = $receipt->id;
        try {
            $outcome = $this->processInner($owner, $receipt);
        } catch (Throwable $error) {
            Log::error('egypay webhook processing failed', ['provider' => $receipt->provider, 'receipt' => $id, 'error' => $error->getMessage()]);
            $message = $error->getMessage();
            $this->payments->inStorage($owner, fn () => Store::markReceipt($id, 'failed', null, $message));
            throw $error;
        }
        match ($outcome->kind) {
            WebhookOutcome::PROCESSED => $this->payments->inStorage($owner, fn () => Store::markReceipt($id, 'processed', $outcome->detail, null)),
            WebhookOutcome::AMOUNT_MISMATCH => $this->payments->inStorage($owner, fn () => Store::markReceipt($id, 'processed', $outcome->detail, 'amount mismatch')),
            WebhookOutcome::IGNORED => $this->payments->inStorage($owner, fn () => Store::markReceipt($id, 'ignored', null, $outcome->detail)),
            default => null,
        };

        return $outcome;
    }

    private function processInner(Owner $owner, WebhookReceipt $receipt): WebhookOutcome
    {
        $event = $receipt->event();
        $payment = $this->payments->inStorage($owner, fn () => Store::findForProvider(
            $receipt->tenantId,
            $receipt->provider,
            $event->reference,
            $event->providerReference,
            $event->transactionId,
        ));
        if ($payment === null) {
            return WebhookOutcome::ignored('no payment of this owner and provider matches the webhook');
        }
        if ($event->kind === WebhookKind::Dispute) {
            return $this->dispute($owner, $payment, $event);
        }
        $driver = $this->payments->driverFor($owner, $receipt->provider);
        $capabilities = $driver->capabilities();
        $canInquire = $capabilities->supports(Operation::Inquire);
        // A paid payment that asked to save the card, on a webhook without a card: the driver's
        // inquiry is where it finds the card.
        $wantsCard = $event->kind === WebhookKind::Payment && $event->card === null && $event->status === PaymentStatus::Paid
            && $payment->paymentRef()->saveCardFor !== null && $canInquire;
        // A refund or void event carries the refund's amount, not the payment's totals: when the
        // provider can be asked, its inquiry settles the totals instead. An event asking for the
        // merchant's completion call goes through the inquiry, which completes it once.
        $trustPayload = $capabilities->signatureCoversOutcome && $event->completion === null
            && ($event->kind === WebhookKind::Payment || ! $canInquire);
        if ($trustPayload) {
            $applied = $this->payments->apply($owner, $payment->id, Update::fromWebhook($event)->policy($driver->config()->amountPolicy()));
            $wantsCountry = $event->kind === WebhookKind::Payment && $event->payerCountry === null
                && $applied->payment->routingRule !== null && $applied->payment->payerCountry === null && $canInquire;
            if ($wantsCard && app()->bound(CardHooks::class)) {
                /** @var CardHooks $cards */
                $cards = app(CardHooks::class);
                $wantsCard = ! $this->payments->inStorage($owner, fn () => $cards->savedBy($applied->payment));
            }
            if (($wantsCard || $wantsCountry) && ! $applied->mismatch && $applied->payment->status === PaymentStatus::Paid) {
                // Best effort: the payment settled from the signed webhook already.
                try {
                    $this->payments->syncPayment($applied->payment);
                } catch (Throwable $error) {
                    Log::warning('egypay saved card and country lookup failed', ['reference' => $applied->payment->reference, 'error' => $error->getMessage()]);
                }
            }
        } else {
            // The signature proves who sent it, not what happened: ask the provider, with the ids
            // the verified callback carries.
            $payment = $this->payments->rememberIds($payment, $event->providerReference, $event->transactionId);
            $applied = $this->payments->syncPayment($payment);
        }

        return $applied->mismatch
            ? WebhookOutcome::amountMismatch($applied->payment->reference)
            : WebhookOutcome::processed($applied->payment->reference);
    }

    /**
     * Process receipts of this scope that failed (or were never processed), last touched before
     * `$olderThanSeconds`, with fewer than `$maxAttempts` attempts.
     *
     * @return array{0: int, 1: int} (receipts tried, receipts processed)
     */
    public function retryFailed(int $olderThanSeconds, int $limit, int $maxAttempts): array
    {
        $owner = $this->payments->owner();
        $before = Carbon::now()->subSeconds($olderThanSeconds);
        $receipts = $this->payments->inStorage($owner, fn () => Store::retryableReceipts($owner->key, $before, $limit, $maxAttempts));
        $succeeded = 0;
        foreach ($receipts as $receipt) {
            try {
                $this->process($receipt);
                $succeeded++;
            } catch (Throwable) {
                // Recorded on the receipt.
            }
        }

        return [count($receipts), $succeeded];
    }

    private function dispute(Owner $owner, PaymentTransaction $payment, WebhookEvent $event): WebhookOutcome
    {
        $dispute = $event->dispute;
        if ($dispute === null) {
            return WebhookOutcome::ignored('a dispute event without a dispute');
        }
        $this->payments->inStorage($owner, function () use ($payment, $event, $dispute): void {
            Store::recordEvent($payment->id, $payment->status, $payment->status, Source::Webhook, $event->rawStatus, "dispute {$dispute->id} {$dispute->state}", $event->raw);
            Store::flagReview($payment->id, "dispute: {$dispute->id} ({$dispute->state})");
        });
        $updated = $this->payments->inStorage($owner, fn () => Store::findId($payment->id)) ?? $payment;
        self::dispatchIn($owner, new PaymentDisputed($updated, $dispute, $event->amount));

        return WebhookOutcome::processed($payment->reference);
    }
}
