<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\PaymentStatus;
use Egypay\Store\Intents;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Store;

/**
 * What an attempt's report means for its intent, inside the attempt's row lock: the first paid
 * attempt pays the intent (a conditional update, so concurrent attempts can't both win) and a
 * later one is a double payment.
 */
final class IntentClaims
{
    /**
     * The review reason after `$current` (locked) moved to `$target`, adding to `$review` (null:
     * none): on the transition to paid, the attempt claims its intent; when another attempt
     * already paid it, the customer paid twice; when the intent was cancelled, the payment is late.
     */
    public static function claim(PaymentTransaction $current, bool $transition, PaymentStatus $target, ?string $review): ?string
    {
        if ($current->intentId === null || ! $transition || $target !== PaymentStatus::Paid) {
            return $review;
        }
        $intent = Intents::lock($current->intentId);
        // Money taken for an intent cancelled meanwhile: it still pays it, and someone must look.
        if ($intent->status === 'cancelled') {
            $late = "intent {$intent->reference} was cancelled before this attempt was paid";
            $review = $review === null ? $late : "{$review}; {$late}";
        }
        $won = $intent->paidTransactionId === null
            ? Intents::claimPaid($intent->id, $current->id)
            : $intent->paidTransactionId === $current->id;
        if ($won) {
            return $review;
        }
        $twice = "intent {$intent->reference} was already paid by another attempt: the customer paid twice";

        return $review === null ? $twice : "{$review}; {$twice}";
    }

    /**
     * Whether `$payment` may make its completion call (inside a transaction): not when another
     * attempt of its intent paid it or holds a live completion claim.
     */
    public static function mayComplete(PaymentTransaction $payment): bool
    {
        if ($payment->intentId === null) {
            return true;
        }
        // The attempt's row first, then its intent: the order reports take, so they never deadlock.
        Store::lock($payment->id);
        $intent = Intents::lock($payment->intentId);
        if ($intent->paidTransactionId !== null && $intent->paidTransactionId !== $payment->id) {
            return false;
        }
        foreach (Intents::attempts($payment->intentId) as $other) {
            if ($other->id !== $payment->id && $other->completionRequestedAt !== null
                && ! in_array($other->status, [PaymentStatus::Failed, PaymentStatus::Expired, PaymentStatus::Cancelled], true)) {
                return false;
            }
        }

        return true;
    }
}
