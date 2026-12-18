<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Config\AmountPolicy;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\WebhookEvent;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Store\Source;
use Egypay\WebhookKind;

/** A status report to apply to a stored payment. */
final class Update
{
    public ?string $rawStatus = null;

    public ?Money $amount = null;

    public ?Money $refunded = null;

    public ?string $providerReference = null;

    public ?string $transactionId = null;

    public ?PaymentMethod $method = null;

    public mixed $payload = null;

    public ?string $note = null;

    public AmountPolicy $policy = AmountPolicy::Exact;

    public ?CardToken $card = null;

    public ?string $payerCountry = null;

    public ?Money $settled = null;

    public ?Money $customerPaid = null;

    public function __construct(public PaymentStatus $status, public Source $source) {}

    public function policy(AmountPolicy $policy): self
    {
        $this->policy = $policy;

        return $this;
    }

    public static function fromInquiry(Inquiry $inquiry): self
    {
        $update = new self($inquiry->status, Source::Inquiry);
        $update->rawStatus = $inquiry->rawStatus;
        $update->amount = $inquiry->amount;
        $update->refunded = $inquiry->refunded;
        $update->providerReference = $inquiry->providerReference;
        $update->transactionId = $inquiry->transactionId;
        $update->method = $inquiry->method;
        $update->payload = $inquiry->raw;
        $update->card = $inquiry->card;
        $update->payerCountry = $inquiry->payerCountry;
        $update->settled = $inquiry->settled;
        $update->customerPaid = $inquiry->customerPaid;

        return $update;
    }

    /** A webhook's report: a refund or void event's amount is the refund's, so only payment events carry one. */
    public static function fromWebhook(WebhookEvent $event): self
    {
        $payment = $event->kind === WebhookKind::Payment;
        $update = new self($event->status, Source::Webhook);
        $update->rawStatus = $event->rawStatus;
        $update->amount = $payment ? $event->amount : null;
        $update->providerReference = $event->providerReference;
        $update->transactionId = $event->transactionId;
        $update->method = $event->method;
        $update->payload = $event->raw;
        $update->card = $payment ? $event->card : null;
        $update->payerCountry = $event->payerCountry;

        return $update;
    }
}
