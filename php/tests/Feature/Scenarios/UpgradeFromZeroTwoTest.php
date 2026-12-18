<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Routing\RuleSet;
use Egypay\Routing\RuleSources;
use Egypay\Routing\Selection;
use Egypay\Routing\StaticRules;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Schema;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;

// A database built with the 0.2 migrations (frozen in tests/Fixtures/migrations-0.2), seeded the
// way 0.2 wrote it, then migrated with the current migrations.

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

/** An open intent as 0.2 stored it (no routing decision). */
function upgradeZeroTwoInsertIntent(string $reference, string $country): int
{
    $now = Carbon::now()->format('Y-m-d H:i:s');
    $request = CheckoutRequest::make(Money::egp(100000));
    $request->customer->country = $country;
    $request->reference = '';

    return (int) DB::table('payment_intents')->insertGetId([
        'tenant_id' => '',
        'reference' => $reference,
        'amount_minor' => 100000,
        'currency' => 'EGP',
        'status' => 'open',
        'customer' => json_encode($request->customer->toArray()),
        'items' => '[]',
        'metadata' => '{}',
        'options' => json_encode($request->toArray()),
        'beneficiary_id' => '',
        'created_at' => $now,
        'updated_at' => $now,
    ]);
}

/** A `pending` payment and its event as 0.2 stored them. */
function upgradeZeroTwoInsertPayment(string $reference): int
{
    $now = Carbon::now()->format('Y-m-d H:i:s');
    $id = (int) DB::table('payment_transactions')->insertGetId([
        'tenant_id' => '',
        'provider' => 'fake',
        'driver' => 'fake',
        'reference' => $reference,
        'amount_minor' => 25000,
        'refunded_minor' => 0,
        'currency' => 'EGP',
        'status' => 'pending',
        'metadata' => '{}',
        'created_at' => $now,
        'updated_at' => $now,
    ]);
    DB::table('payment_transaction_events')->insert([
        'tenant_id' => '',
        'payment_transaction_id' => $id,
        'to_status' => 'pending',
        'source' => 'checkout',
        'created_at' => $now,
    ]);

    return $id;
}

scenario('S-UPG-002', 'A 0.2 database upgrades with its open intents', function () {
    $database = Runtime::boot(migrate: false);
    $status = Artisan::call('migrate', ['--database' => $database, '--path' => __DIR__.'/../../Fixtures/migrations-0.2', '--realpath' => true, '--force' => true]);
    expect($status)->toBe(0)
        ->and(DB::getSchemaBuilder()->hasColumn('payment_intents', 'rules_hash'))->toBeFalse();
    $id = upgradeZeroTwoInsertIntent('pi_old_open', 'DE');
    upgradeZeroTwoInsertPayment('pay_old_02');

    // Upgrade: the migrations 0.2 already ran are skipped, the rest run.
    Schema::migrate($database);
    expect(DB::getSchemaBuilder()->hasColumn('payment_intents', 'rules_hash'))->toBeTrue();

    Runtime::fake('fake');
    $payments = Payments::current();
    $intent = $payments->intent('pi_old_open');
    expect($intent->id)->toBe($id)
        ->and($intent->rulesHash)->toBeNull();
    $old = $payments->findOrFail('pay_old_02');
    expect($old->baseAmount)->toBeNull()
        ->and($old->routingRule)->toBeNull();

    // With no rules, the old intent routes exactly as before.
    expect($payments->decision('pi_old_open'))->toBeNull();
    $options = $payments->options('pi_old_open');
    expect($options)->not->toBeEmpty();
    foreach ($options as $option) {
        expect($option->role)->toBeNull()->and($option->rate)->toBeNull();
    }

    // With rules, it is decided the next time it is used (its stored decision was NULL).
    Runtime::egypay()->setRulesSources((new RuleSources)->with((new StaticRules)->central(RuleSet::fromJson('{ "version": "1", "rules": [
        { "id": "abroad", "kind": "route",
          "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
          "then": { "gateways": [ { "gateway": "fake" } ] } } ] }'))));
    $started = $payments->execute('pi_old_open', Selection::of('fake'));
    expect($started->payment->routingRule)->toBe('abroad');
    $intent = $payments->intent('pi_old_open');
    expect($intent->country)->toBe('DE')
        ->and($intent->rulesHash)->not->toBeNull();
});
