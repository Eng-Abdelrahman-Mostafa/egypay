<?php

declare(strict_types=1);

namespace Egypay\Drivers\PayPal;

use Egypay\Completion;
use Egypay\Config\DriverConfig;
use Egypay\Gateway\Dispute;
use Egypay\Gateway\WebhookEvent;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Support\Json;
use Egypay\WebhookKind;

/** Normalises verified PayPal webhook events. */
final class PayPalEvents
{
    /** Normalise a verified event. */
    public static function parse(DriverConfig $config, mixed $event): WebhookEvent
    {
        $id = Json::text($event, '/id') ?? '';
        $kindName = Json::text($event, '/event_type') ?? '';
        $resource = Json::at($event, '/resource');
        [$kind, $status] = match (true) {
            $kindName === 'PAYMENT.CAPTURE.COMPLETED' => [WebhookKind::Payment, PaymentStatus::Paid],
            in_array($kindName, ['PAYMENT.CAPTURE.DECLINED', 'PAYMENT.CAPTURE.DENIED'], true) => [WebhookKind::Payment, PaymentStatus::Failed],
            $kindName === 'PAYMENT.CAPTURE.REFUNDED' => [WebhookKind::Refund, PaymentStatus::PartiallyRefunded],
            in_array($kindName, ['PAYMENT.REFUND.PENDING', 'PAYMENT.REFUND.FAILED'], true) => [WebhookKind::Refund, PaymentStatus::Paid],
            $kindName === 'PAYMENT.CAPTURE.REVERSED', str_starts_with($kindName, 'CUSTOMER.DISPUTE.') => [WebhookKind::Dispute, PaymentStatus::Paid],
            // CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest.
            default => [WebhookKind::Payment, PaymentStatus::Pending],
        };
        $parsed = new WebhookEvent($config->name, $status, $kindName, "paypal:{$id}");
        $parsed->kind = $kind;
        if ($kindName === 'CHECKOUT.ORDER.APPROVED') {
            $parsed->providerReference = Json::text($resource, '/id');
            $parsed->reference = Json::text($resource, '/purchase_units/0/custom_id');
            $parsed->completion = Completion::Capture;
            $parsed->payerCountry = Json::text($resource, '/payer/address/country_code');
        } elseif ($kindName === 'PAYMENT.CAPTURE.REVERSED') {
            // A reversal's resource is a refund (PayPal took the money back), like a refund's.
            $parsed->transactionId = self::captureOfRefund($resource);
            $parsed->reference = Json::text($resource, '/custom_id');
            $parsed->dispute = new Dispute(Json::text($resource, '/id') ?? '', 'reversed', Json::firstText($resource, ['/status_details/reason', '/note_to_payer']));
            $parsed->amount = PayPalOrders::moneyOf(Json::at($resource, '/amount'));
        } elseif (str_starts_with($kindName, 'CUSTOMER.DISPUTE.')) {
            $parsed->transactionId = Json::text($resource, '/disputed_transactions/0/seller_transaction_id');
            $parsed->dispute = new Dispute(Json::text($resource, '/dispute_id') ?? '', Json::text($resource, '/status') ?? '', Json::text($resource, '/reason'));
        } elseif ($kind === WebhookKind::Refund) {
            $parsed->transactionId = self::captureOfRefund($resource);
            $parsed->reference = Json::text($resource, '/custom_id');
            $parsed->amount = PayPalOrders::moneyOf(Json::at($resource, '/amount'));
        } elseif (str_starts_with($kindName, 'PAYMENT.CAPTURE.')) {
            $parsed->transactionId = Json::text($resource, '/id');
            $parsed->providerReference = Json::text($resource, '/supplementary_data/related_ids/order_id');
            $parsed->reference = Json::text($resource, '/custom_id');
            if ($status === PaymentStatus::Paid) {
                $parsed->amount = PayPalOrders::moneyOf(Json::at($resource, '/amount'));
            }
        }
        $parsed->method = PaymentMethod::payPal();
        $parsed->raw = Redactor::value($event, $config->secretValues());

        return $parsed;
    }

    /** The capture id in a refund's `up` link. */
    public static function captureOfRefund(mixed $resource): ?string
    {
        $links = Json::at($resource, '/links');
        foreach (is_array($links) ? $links : [] as $link) {
            if (Json::text($link, '/rel') !== 'up') {
                continue;
            }
            $href = Json::text($link, '/href');
            if ($href === null) {
                continue;
            }
            $parts = explode('/captures/', $href);
            if (count($parts) > 1) {
                return rtrim($parts[1], '/');
            }
        }

        return null;
    }
}
