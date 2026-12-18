<?php

declare(strict_types=1);

namespace Egypay\Drivers\Stripe;

use Egypay\Config\DriverConfig;
use Egypay\Drivers\Stripe;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Dispute;
use Egypay\Gateway\WebhookEvent;
use Egypay\Money\Currency;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Support\Json;
use Egypay\WebhookKind;

/** Normalises verified Stripe snapshot events. */
final class StripeEvents
{
    /** The release train of an API version (`2026-12-16.endive` → `endive`). */
    public static function train(string $version): string
    {
        $at = strrpos($version, '.');

        return $at === false ? $version : substr($version, $at + 1);
    }

    /**
     * Normalise a verified event.
     *
     * @throws EgypayException config (a thin event), invalid_request (another API release train)
     */
    public static function parse(DriverConfig $config, mixed $event, int $signedAt): WebhookEvent
    {
        $data = Json::at($event, '/data');
        if (Json::text($event, '/object') === 'v2.core.event' || ! is_array($data) || ! array_key_exists('object', $data)) {
            throw EgypayException::config("{$config->name}: a thin Stripe event; the webhook endpoint must send snapshot events");
        }
        $pinned = $config->get('api_version') ?? Stripe::API_VERSION;
        $version = Json::text($event, '/api_version');
        if ($version !== null && self::train($version) !== self::train($pinned)) {
            throw EgypayException::invalidRequest("{$config->name}: the webhook endpoint renders events with API version {$version}, not the ".self::train($pinned).' release train egypay pins');
        }
        $id = Json::text($event, '/id') ?? '';
        $kindName = Json::text($event, '/type') ?? '';
        $object = $data['object'];
        $fallback = Currency::of('USD');
        $kind = WebhookKind::Payment;
        switch (true) {
            case in_array($kindName, ['checkout.session.completed', 'checkout.session.async_payment_succeeded'], true):
                $status = StripeStatus::session($object);
                break;
            case $kindName === 'checkout.session.async_payment_failed':
                $status = PaymentStatus::Failed;
                break;
            case $kindName === 'checkout.session.expired':
                $status = PaymentStatus::Expired;
                break;
            case in_array($kindName, ['payment_intent.succeeded', 'payment_intent.payment_failed', 'payment_intent.canceled', 'payment_intent.requires_action', 'payment_intent.amount_capturable_updated'], true):
                // A failed attempt inside a Checkout Session can be retried on the page; only a
                // token charge (off-session) fails for good.
                $offSession = Json::text($object, '/metadata/egypay_flow') === 'off_session';
                $status = $kindName === 'payment_intent.payment_failed' && $offSession
                    ? PaymentStatus::Failed
                    : StripeStatus::intent(Json::text($object, '/status') ?? '', ! $offSession);
                break;
            case $kindName === 'charge.refunded':
                $kind = WebhookKind::Refund;
                $status = StripeStatus::refunded($object, PaymentStatus::Paid);
                break;
            case str_starts_with($kindName, 'refund.'):
                $kind = WebhookKind::Refund;
                $status = PaymentStatus::Paid;
                break;
            case str_starts_with($kindName, 'charge.dispute.'):
                $kind = WebhookKind::Dispute;
                $status = PaymentStatus::Paid;
                break;
            default:
                $status = PaymentStatus::Pending;
        }
        $parsed = new WebhookEvent($config->name, $status, $kindName, $id === '' ? "stripe:{$kindName}:{$signedAt}" : "stripe:{$id}");
        $parsed->kind = $kind;
        $parsed->signedAt = $signedAt;
        switch (Json::text($object, '/object') ?? '') {
            case 'checkout.session':
                $parsed->reference = Json::firstText($object, ['/metadata/egypay_reference', '/client_reference_id']);
                $parsed->providerReference = Json::text($object, '/id');
                $parsed->transactionId = Json::firstText($object, ['/payment_intent/id', '/payment_intent']);
                if ($status === PaymentStatus::Paid) {
                    $parsed->amount = StripeAmounts::at($object, '/amount_total', $fallback);
                }
                break;
            case 'payment_intent':
                $parsed->reference = Json::text($object, '/metadata/egypay_reference');
                $parsed->transactionId = Json::text($object, '/id');
                if ($status === PaymentStatus::Paid) {
                    $parsed->amount = StripeAmounts::at($object, '/amount_received', $fallback);
                } elseif ($status === PaymentStatus::Authorized) {
                    $parsed->amount = StripeAmounts::at($object, '/amount_capturable', $fallback);
                }
                break;
            case 'charge':
                $parsed->transactionId = Json::text($object, '/payment_intent');
                $parsed->reference = Json::text($object, '/metadata/egypay_reference');
                if ($kind === WebhookKind::Refund) {
                    $parsed->amount = StripeAmounts::at($object, '/amount_refunded', $fallback);
                }
                break;
            case 'refund':
                $parsed->transactionId = Json::text($object, '/payment_intent');
                $parsed->reference = Json::text($object, '/metadata/egypay_reference');
                break;
            case 'dispute':
                $parsed->transactionId = Json::text($object, '/payment_intent');
                $parsed->dispute = new Dispute(Json::text($object, '/id') ?? '', Json::text($object, '/status') ?? '', Json::text($object, '/reason'));
                $parsed->amount = StripeAmounts::at($object, '/amount', $fallback);
                break;
        }
        $parsed->raw = Redactor::value($event, $config->secretValues());

        return $parsed;
    }
}
