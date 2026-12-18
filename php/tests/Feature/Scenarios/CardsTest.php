<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\PaymentSucceeded;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Payouts\FakePayouts;
use Egypay\Payouts\PayoutRequest;
use Egypay\Payouts\PayoutStatus;
use Egypay\Store\Store;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;

/*
 * Saved cards (tokens kept only from verified sources, encrypted, charged on the gateway that
 * saved them) and payouts (idempotent, destination encrypted, unknown outcomes kept pending).
 */

afterEach(fn () => Runtime::shutdown());

function cardCustomer(string $id): Customer
{
    return new Customer('Mona', 'Adel', 'mona@example.test', '+201000000000', $id);
}

/** A save-card checkout of 10.00 for `$customerId`, paid by a signed webhook carrying the token. */
function saveACard(Payments $payments, string $customerId): string
{
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))
        ->customer(cardCustomer($customerId))->saveCard())->payment->reference;
    $webhook = FakeGateway::webhook(FakeGateway::TEST_SECRET, [
        'reference' => $reference,
        'status' => 'paid',
        'amount_minor' => 1000,
        'currency' => 'EGP',
        'card_token' => FakeGateway::tokenFor($reference),
        'card_last_four' => '4242',
        'card_brand' => 'visa',
    ]);
    expect((new Webhooks($payments))->handle('fake', $webhook)->status)->toBe(200);

    return $reference;
}

scenario('S-CARD-001', 'A saved card is charged on its gateway, for its customer only', function () {
    Runtime::boot();
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $first = saveACard($payments, 'cust-1');

    $cards = $payments->savedCards('cust-1');
    expect($cards)->toHaveCount(1);
    $card = $cards[0];
    expect($card->lastFour)->toBe('4242')
        ->and($card->provider)->toBe('fake')
        ->and($card->reference)->toBe($first)
        // Stored encrypted, never serialized.
        ->and($card->token)->not->toBeNull()
        ->and($card->token)->not->toBe(FakeGateway::tokenFor($first))
        ->and(DB::table('payment_saved_cards')->where('id', $card->id)->value('token'))->not->toContain(FakeGateway::tokenFor($first))
        ->and($card->toArray())->not->toHaveKey('token')
        ->and($card->toArray())->not->toHaveKey('token_hash');

    // Saving the same card again keeps one row.
    $again = FakeGateway::webhook(FakeGateway::TEST_SECRET, ['event_id' => 'evt_again', 'reference' => $first, 'status' => 'paid', 'amount_minor' => 1000, 'currency' => 'EGP', 'card_token' => FakeGateway::tokenFor($first)]);
    (new Webhooks($payments))->handle('fake', $again);
    expect($payments->savedCards('cust-1'))->toHaveCount(1);

    $charged = $payments->chargeSavedCard($card->id, CheckoutRequest::make(Money::egp(7500))->customer(cardCustomer('cust-1')));
    expect($charged->payment->status)->toBe(PaymentStatus::Paid)
        ->and($charged->payment->provider)->toBe('fake')
        ->and($fake->savedCardCharges())->toBe([[$charged->payment->reference, FakeGateway::tokenFor($first)]])
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(2);

    // Another customer can't use it.
    Runtime::fails('invalid_request', fn () => $payments->chargeSavedCard($card->id, CheckoutRequest::make(Money::egp(7500))->customer(cardCustomer('cust-2'))));

    $payments->deleteSavedCard($card->id);
    expect($payments->savedCards('cust-1'))->toBe([])
        ->and(DB::table('payment_saved_cards')->where('id', $card->id)->value('token'))->toBeNull();
    Runtime::fails('not_found', fn () => $payments->chargeSavedCard($card->id, CheckoutRequest::make(Money::egp(7500))->customer(cardCustomer('cust-1'))));
});

scenario('S-CARD-002', 'Cards are kept only when asked and for a payment that succeeded', function () {
    Runtime::boot();
    Runtime::fake();
    $payments = Runtime::payments();
    $webhooks = new Webhooks($payments);

    // Not asked to save: a token in the webhook is ignored.
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->customer(cardCustomer('cust-3')))->payment->reference;
    $webhooks->handle('fake', FakeGateway::webhook(FakeGateway::TEST_SECRET, ['reference' => $reference, 'status' => 'paid', 'amount_minor' => 1000, 'currency' => 'EGP', 'card_token' => 'tok_x']));
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and($payments->savedCards('cust-3'))->toBe([]);

    // Asked, but a failed payment saves nothing.
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->customer(cardCustomer('cust-3'))->saveCard())->payment->reference;
    $webhooks->handle('fake', FakeGateway::webhook(FakeGateway::TEST_SECRET, ['reference' => $reference, 'status' => 'failed', 'card_token' => 'tok_y']));
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Failed)
        ->and($payments->savedCards('cust-3'))->toBe([])
        ->and(DB::table('payment_saved_cards')->count())->toBe(0);
});

scenario('S-CARD-003', 'Payouts are idempotent and never resent when the outcome is unknown', function () {
    Runtime::boot();
    $fake = new FakePayouts;
    Runtime::egypay()->extendPayouts($fake);
    $payouts = Runtime::payments()->payouts();
    $request = fn () => PayoutRequest::make(Money::egp(25000), 'wallet', '01012345678', 'payout-1')->recipientName('Mona Adel');

    $sent = $payouts->send('fake', $request());
    expect($sent->destinationHint)->toBe('…5678')
        ->and($sent->destination)->not->toBe('01012345678')
        ->and($sent->destination)->not->toContain('01012345678')
        ->and($sent->toArray())->not->toHaveKey('destination');
    $again = $payouts->send('fake', $request());
    expect($again->reference)->toBe($sent->reference)
        ->and($fake->sent())->toHaveCount(1);

    Runtime::fails('idempotency_conflict', fn () => $payouts->send('fake', PayoutRequest::make(Money::egp(25000), 'wallet', '01099999999', 'payout-1')));

    // A timeout: the transfer may have gone out. It stays pending; the same key returns it.
    $fake->failNext(EgypayException::timedOut('fake'));
    $unknown = null;
    try {
        $payouts->send('fake', PayoutRequest::make(Money::egp(1000), 'wallet', '01011111111', 'payout-2'));
    } catch (EgypayException $error) {
        $unknown = $error;
    }
    expect($unknown)->not->toBeNull();
    $pending = $payouts->send('fake', PayoutRequest::make(Money::egp(1000), 'wallet', '01011111111', 'payout-2'));
    expect($pending->payoutStatus())->toBe(PayoutStatus::Pending)
        ->and($fake->sent())->toHaveCount(1);

    // The provider says it arrived.
    $fake->setStatus($pending->reference, PayoutStatus::Succeeded);
    $done = $payouts->sync($pending->reference);
    expect($done->payoutStatus())->toBe(PayoutStatus::Succeeded)
        ->and($done->completedAt)->not->toBeNull()
        ->and(DB::table('payment_payouts')->where('reference', $pending->reference)->value('status'))->toBe('succeeded')
        ->and(DB::table('payment_payouts')->where('reference', $pending->reference)->value('completed_at'))->not->toBeNull();
});

scenario('S-CARD-004', 'Payout provider calls are refused inside a database transaction', function () {
    Runtime::boot();
    $fake = new FakePayouts;
    Runtime::egypay()->extendPayouts($fake);
    $payouts = Runtime::payments()->payouts();
    $request = fn () => PayoutRequest::make(Money::egp(5000), 'wallet', '01012345678', 'payout-tx');

    // The refusal is caught and the transaction commits, so a row written before the check
    // would stay.
    $refused = null;
    Store::transaction(function () use ($payouts, $request, &$refused): void {
        try {
            $payouts->send('fake', $request());
        } catch (EgypayException $error) {
            $refused = $error;
        }
    });
    expect($refused?->errorCode)->toBe('framework')
        ->and($fake->sent())->toBeEmpty()
        ->and(DB::table('payment_payouts')->count())->toBe(0);

    $sent = $payouts->send('fake', $request());
    expect($fake->sent())->toHaveCount(1)
        ->and($sent->payoutStatus())->toBe(PayoutStatus::Pending);

    $fake->setStatus($sent->reference, PayoutStatus::Succeeded);
    $refused = null;
    Store::transaction(function () use ($payouts, $sent, &$refused): void {
        try {
            $payouts->sync($sent->reference);
        } catch (EgypayException $error) {
            $refused = $error;
        }
    });
    expect($refused?->errorCode)->toBe('framework')
        ->and($payouts->find($sent->reference)?->payoutStatus())->toBe(PayoutStatus::Pending);

    expect($payouts->sync($sent->reference)->payoutStatus())->toBe(PayoutStatus::Succeeded);
});
