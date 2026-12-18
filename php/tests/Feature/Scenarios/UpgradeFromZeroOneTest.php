<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Support\Parallel;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Schema;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;

// A database built with the 0.1 migrations (frozen in tests/Fixtures/migrations-0.1), seeded the
// way 0.1 wrote it, then migrated with the current migrations.

afterEach(fn () => Runtime::shutdown());

/** A payment and its `pending` event as 0.1 stored them (owner column `tenant_key`). */
function upgradeZeroOneInsertPayment(string $tenant, string $reference, string $status): int
{
    $now = Carbon::now()->format('Y-m-d H:i:s');
    $id = (int) DB::table('payment_transactions')->insertGetId([
        'tenant_key' => $tenant,
        'provider' => 'fake',
        'driver' => 'fake',
        'reference' => $reference,
        'amount_minor' => 25000,
        'refunded_minor' => 0,
        'currency' => 'EGP',
        'status' => $status,
        'metadata' => '{}',
        'created_at' => $now,
        'updated_at' => $now,
    ]);
    DB::table('payment_transaction_events')->insert([
        'payment_transaction_id' => $id,
        'to_status' => 'pending',
        'source' => 'checkout',
        'created_at' => $now,
    ]);

    return $id;
}

/** The upgrade of a 0.1 database on `$engine`, and its payments afterwards. */
function upgradeZeroOneDatabase(string $engine): void
{
    $database = Runtime::boot(engine: $engine, migrate: false);
    $status = Artisan::call('migrate', ['--database' => $database, '--path' => __DIR__.'/../../Fixtures/migrations-0.1', '--realpath' => true, '--force' => true]);
    expect($status)->toBe(0)
        ->and(DB::getSchemaBuilder()->hasColumn('payment_transactions', 'tenant_key'))->toBeTrue()
        ->and(DB::getSchemaBuilder()->hasColumn('payment_transaction_events', 'tenant_id'))->toBeFalse();

    $central = upgradeZeroOneInsertPayment('', 'pay_old_central', 'pending');
    $tenant = upgradeZeroOneInsertPayment('7', 'pay_old_tenant', 'paid');
    $now = Carbon::now()->format('Y-m-d H:i:s');
    DB::table('payment_webhook_receipts')->insert([
        'tenant_key' => '',
        'provider' => 'fake',
        'event_key' => 'evt_old',
        'status' => 'processed',
        'attempts' => 1,
        'event' => '{}',
        'created_at' => $now,
        'updated_at' => $now,
    ]);

    // Upgrade: the migrations 0.1 already ran are skipped, the rest run.
    Schema::migrate($database);
    expect(DB::getSchemaBuilder()->hasColumn('payment_transactions', 'tenant_key'))->toBeFalse()
        ->and(DB::table('payment_transaction_events')->orderBy('id')->pluck('tenant_id')->map(fn ($id) => (string) $id)->all())->toBe(['', '7'])
        ->and((array) DB::table('payment_webhook_receipts')->where('event_key', 'evt_old')->first(['tenant_id', 'status']))->toBe(['tenant_id' => '', 'status' => 'processed']);

    $payments = Payments::current();
    $old = $payments->findOrFail('pay_old_central');
    expect($old->id)->toBe($central)
        ->and($old->tenantId)->toBe('')
        ->and($old->needsReview)->toBeFalse();
    $theirs = $payments->scope(Scope::tenant('7'))->findOrFail('pay_old_tenant');
    expect($theirs->id)->toBe($tenant)
        ->and($theirs->status)->toBe(PaymentStatus::Paid)
        ->and($payments->find('pay_old_tenant'))->toBeNull();

    // A 0.1 payment still settles through a webhook, with the current pipeline.
    Runtime::fake();
    $response = (new Webhooks($payments))->handle('fake', FakeGateway::paidWebhook('pay_old_central', Money::egp(25000)));
    expect($response->status)->toBe(200);
    $settled = $payments->findOrFail('pay_old_central');
    expect($settled->status)->toBe(PaymentStatus::Paid)
        ->and($settled->paid)->toEqual(Money::egp(25000))
        ->and($payments->history('pay_old_central'))->toHaveCount(2)
        ->and($payments->outbox('pay_old_central'))->toHaveCount(1);

    // A new payment works next to them.
    expect($payments->checkout('fake', CheckoutRequest::make(Money::egp(1000)))->payment->tenantId)->toBe('');
}

scenario('S-UPG-001', 'A 0.1 database upgrades with its payments', fn () => upgradeZeroOneDatabase('sqlite'));

// The same upgrade on the server engines (their column renames and index rebuilds differ).
test('a 0.1 database upgrades with its payments on a server engine', function (string $engine) {
    Parallel::requireEngine($engine);
    upgradeZeroOneDatabase($engine);
})->with(Parallel::ENGINES);
