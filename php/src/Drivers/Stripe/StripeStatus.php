<?php

declare(strict_types=1);

namespace Egypay\Drivers\Stripe;

use Egypay\Exceptions\EgypayException;
use Egypay\OperationStatus;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Support\Json;

/** Stripe's status tables and payment method names. */
final class StripeStatus
{
    /**
     * The status of a PaymentIntent. `$session`: it belongs to a Checkout Session (the customer
     * may retry a failed attempt on the page, so it stays pending).
     */
    public static function intent(string $status, bool $session): PaymentStatus
    {
        return match ($status) {
            'succeeded' => PaymentStatus::Paid,
            'requires_capture' => PaymentStatus::Authorized,
            'canceled' => PaymentStatus::Cancelled,
            'requires_action' => PaymentStatus::RequiresAction,
            'requires_payment_method' => $session ? PaymentStatus::Pending : PaymentStatus::Failed,
            default => PaymentStatus::Pending,
        };
    }

    /**
     * The status of a Checkout Session (with its expanded PaymentIntent, when there is one).
     *
     * @param  array<mixed>|mixed  $session
     */
    public static function session(mixed $session): PaymentStatus
    {
        $status = Json::text($session, '/status') ?? '';
        $paid = Json::text($session, '/payment_status') ?? '';
        $result = match (true) {
            $paid === 'paid' => PaymentStatus::Paid,
            $status === 'expired' => PaymentStatus::Expired,
            default => PaymentStatus::Pending,
        };
        $intent = Json::at($session, '/payment_intent');
        if (self::isObject($intent)) {
            switch (Json::text($intent, '/status') ?? '') {
                case 'requires_capture':
                    if ($result !== PaymentStatus::Paid) {
                        $result = PaymentStatus::Authorized;
                    }
                    break;
                case 'canceled':
                    if ($result !== PaymentStatus::Paid) {
                        $result = PaymentStatus::Cancelled;
                    }
                    break;
                case 'succeeded':
                    $result = PaymentStatus::Paid;
                    break;
            }
        }

        return $result;
    }

    /**
     * A paid charge's refund progress.
     *
     * @param  array<mixed>|mixed  $charge
     */
    public static function refunded(mixed $charge, PaymentStatus $status): PaymentStatus
    {
        if ($status !== PaymentStatus::Paid) {
            return $status;
        }
        $amount = Json::at($charge, '/amount');
        $amount = is_int($amount) ? $amount : 0;
        $refunded = Json::at($charge, '/amount_refunded');
        $refunded = is_int($refunded) ? $refunded : 0;

        return match (true) {
            $refunded === 0 => $status,
            $amount > 0 && $refunded >= $amount => PaymentStatus::Refunded,
            default => PaymentStatus::PartiallyRefunded,
        };
    }

    /** A capture or cancellation's outcome. */
    public static function operation(string $status): OperationStatus
    {
        return match ($status) {
            'succeeded', 'canceled' => OperationStatus::Succeeded,
            'failed' => OperationStatus::Failed,
            default => OperationStatus::Pending,
        };
    }

    /**
     * The Stripe `payment_method_types` value of a method.
     *
     * @throws EgypayException invalid_request for a method Stripe Checkout doesn't name
     */
    public static function methodType(PaymentMethod $method): string
    {
        return match ($method->type) {
            'card', 'apple_pay', 'google_pay' => 'card',
            'link' => 'link',
            'paypal' => 'paypal',
            'other' => (string) $method->detail,
            default => throw EgypayException::invalidRequest("Stripe Checkout doesn't offer {$method}"),
        };
    }

    /** The method a charge was paid with (`card` + wallet, `link`, `paypal`, other). */
    public static function method(string $kind, ?string $wallet): PaymentMethod
    {
        return match (true) {
            $kind === 'card' && $wallet === 'apple_pay' => PaymentMethod::applePay(),
            $kind === 'card' && $wallet === 'google_pay' => PaymentMethod::googlePay(),
            $kind === 'card' => PaymentMethod::card(),
            $kind === 'link' => PaymentMethod::link(),
            $kind === 'paypal' => PaymentMethod::payPal(),
            default => PaymentMethod::other($kind),
        };
    }

    /** Whether a decoded JSON value is an object. */
    public static function isObject(mixed $value): bool
    {
        return is_array($value) && ($value === [] || ! array_is_list($value));
    }
}
