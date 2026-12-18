<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\Storage;
use Egypay\Credentials\SettingsCredentialsResolver;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Drivers\FakeGateway;
use Egypay\EgypayServiceProvider;
use Egypay\Events\PaymentSucceeded;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Settings\CredentialMap;
use Egypay\Settings\DatabaseSettings;
use Egypay\Settings\SettingsCredentials;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\TenantDatabases;
use Egypay\Tests\Support\Tenants;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

// One database per tenant (SQLite files): stancl/tenancy's database bootstrapper switches the
// default connection to the tenant's database inside its scope.

afterEach(function () {
    EgypayServiceProvider::ignoreMigrations(false);
    TenantDatabases::shutdown();
    Runtime::shutdown();
});

/** The central payment_transactions rows, wherever the current scope is. */
function tenantDatabasesCentralRows(): int
{
    return TenancyBridge::central(fn () => DB::table('payment_transactions')->count());
}

/** How many of egypay's migrations the provider registered with the (central) migrator. */
function tenantDatabasesRegisteredMigrations(): int
{
    $directory = (string) realpath(EgypayServiceProvider::migrationPath());

    return count(array_filter(app('migrator')->paths(), fn (string $path) => str_starts_with((string) realpath($path), $directory)));
}

scenario('S-TEN-003', 'Checkout in a tenant uses the central tables by default', function () {
    // The provider's migrations run centrally; the tenant database has no payment tables.
    Runtime::boot();
    TenantDatabases::install(tenantMigrations: false);
    expect(Runtime::egypay()->config()->storage)->toBe(Storage::Central)
        ->and(tenantDatabasesRegisteredMigrations())->toBeGreaterThan(0);
    $acme = TenantDatabases::create('tenant-secret');
    Runtime::fake();

    [$started, $found, $default, $database] = Tenants::run($acme, function () {
        $payments = Payments::current();
        $started = $payments->checkout('fake', CheckoutRequest::make(Money::egp(7500)));

        return [$started, $payments->find($started->payment->reference), DB::getDefaultConnection(), DB::connection()->getDatabaseName()];
    });
    // The scope really ran on the tenant's own database.
    expect($default)->toBe('tenant')
        ->and($database)->toBe(TenantDatabases::file($acme))
        ->and(basename((string) $database))->toStartWith('tenancy_db_')
        ->and($started->payment->tenantId)->toBe((string) $acme->getTenantKey())
        ->and($found)->not->toBeNull()
        ->and($found?->reference)->toBe($started->payment->reference);
    // The row is in the central table, and the tenant database has no payment tables at all.
    expect(tenantDatabasesCentralRows())->toBe(1)
        ->and(Tenants::run($acme, fn () => DB::getSchemaBuilder()->hasTable('payment_transactions')))->toBeFalse();
});

scenario('S-TEN-004', 'With scoped storage the tables follow the tenant connection', function () {
    // egypay's migrations run only as tenant migrations: the provider registers none centrally,
    // and without EGYPAY_STORAGE the storage follows the tenant connection.
    EgypayServiceProvider::ignoreMigrations();
    $this->refreshApplication();
    Runtime::boot(migrate: false);
    TenantDatabases::install(tenantMigrations: true);
    expect(Runtime::egypay()->config()->storage)->toBe(Storage::Scoped)
        ->and(tenantDatabasesRegisteredMigrations())->toBe(0)
        ->and(DB::getSchemaBuilder()->hasTable('payment_transactions'))->toBeFalse();
    $acme = TenantDatabases::create('tenant-secret');
    Runtime::fake();

    $inTenant = Tenants::run($acme, function () {
        $started = Payments::current()->checkout('fake', CheckoutRequest::make(Money::egp(7500)));
        expect(Payments::current()->find($started->payment->reference))->not->toBeNull();

        return DB::table('payment_transactions')->count();
    });
    expect($inTenant)->toBe(1)
        ->and(TenantDatabases::count($acme, 'payment_transactions'))->toBe(1);
});

scenario('S-BEHALF-004', 'With a database per tenant the mirror lives in the tenant database', function () {
    $seen = [];
    Event::listen(PaymentSucceeded::class, function (PaymentSucceeded $event) use (&$seen): void {
        $seen[] = [$event->payment->tenantId, TenancyBridge::currentTenantId()];
    });
    // The central database and every tenant database carry egypay's tables; storage is scoped.
    Runtime::boot(['EGYPAY_STORAGE' => 'scoped']);
    TenantDatabases::install(tenantMigrations: true);
    $acme = TenantDatabases::create();
    $acmeId = (string) $acme->getTenantKey();
    Runtime::fake();

    $central = Payments::current()->scope(Scope::central());
    $reference = $central->checkout('fake', CheckoutRequest::make(Money::egp(40000))->onBehalfOf($acmeId))->payment->reference;
    $theirs = $central->scope(Scope::tenant($acmeId));
    expect($theirs->findOrFail($reference)->isMirror())->toBeTrue();

    $response = (new Webhooks($central))->handle('fake', FakeGateway::paidWebhook($reference, Money::egp(40000)));
    expect($response->status)->toBe(200)
        ->and($theirs->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and($central->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);
    // Two databases, one row each.
    expect(TenantDatabases::count($acme, 'payment_transactions'))->toBe(1)
        ->and(tenantDatabasesCentralRows())->toBe(1);
    sort($seen);
    expect($seen)->toBe([['', null], [$acmeId, $acmeId]]);
});

scenario('S-SET-003', "A tenant account in its own database's settings table", function () {
    // The provider's migrations run centrally; egypay's migrations (with the settings table) in
    // each tenant database.
    Runtime::boot();
    TenantDatabases::install(tenantMigrations: true);
    $acme = TenantDatabases::create();
    $tenant = Owner::tenant((string) $acme->getTenantKey());
    Runtime::fake();
    Runtime::egypay()->resolveCredentialsWith(new SettingsCredentialsResolver(SettingsCredentials::new(DatabaseSettings::new())->map(
        'fake',
        CredentialMap::new('payment_gateway_fake')
            ->encrypted('secret', 'webhook_secret')
            ->field('label', 'display_name')
            ->modeField('environment')
            ->enabledField('is_active'),
    )));
    $crypt = LaravelCrypt::fromApp();
    $settings = DatabaseSettings::new();
    $settings->put($tenant, 'payment_gateway_fake', 'webhook_secret', $crypt->encrypt('acme-own-db'));
    $settings->put($tenant, 'payment_gateway_fake', 'environment', 'test');
    $settings->put($tenant, 'payment_gateway_fake', 'is_active', true);

    // The rows are in the tenant's database, not the central one.
    expect(TenantDatabases::count($acme, 'settings'))->toBe(3)
        ->and(DB::table('settings')->count())->toBe(0);

    $theirs = Payments::current()->scope(Scope::tenant((string) $acme->getTenantKey()));
    $reference = $theirs->checkout('fake', CheckoutRequest::make(Money::egp(2500)))->payment->reference;
    $signed = FakeGateway::webhook('acme-own-db', ['reference' => $reference, 'status' => 'paid', 'amount_minor' => 2500, 'currency' => 'EGP']);
    $forged = FakeGateway::paidWebhook($reference, Money::egp(2500));
    expect((new Webhooks($theirs))->handle('fake', $forged)->status)->toBe(401)
        ->and((new Webhooks($theirs))->handle('fake', $signed)->status)->toBe(200)
        ->and($theirs->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);
});
