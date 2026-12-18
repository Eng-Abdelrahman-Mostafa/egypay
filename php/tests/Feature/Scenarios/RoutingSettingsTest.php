<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Settings\DatabaseSettings;
use Egypay\Settings\SettingsProviders;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Tenants;
use Illuminate\Support\Carbon;
use Stancl\Tenancy\Database\Models\Tenant;

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

scenario('S-SET-002', 'The routing order is a setting per owner', function () {
    Runtime::boot([
        'EGYPAY_DRIVERS' => 'backup',
        'EGYPAY_BACKUP_DRIVER' => 'fake',
        'EGYPAY_BACKUP_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_ROUTE' => 'fake,backup',
    ]);
    Tenants::install();
    // The settings table is the application's settings source.
    app()->instance(SettingsProviders::class, SettingsProviders::new()->with(DatabaseSettings::new()));
    Runtime::fake('fake');
    Runtime::fake('backup');
    // The tenant's own accounts for both gateways (its tenant data).
    $acme = Tenant::create(['egypay' => ['drivers' => [
        'fake' => ['secret' => FakeGateway::TEST_SECRET],
        'backup' => ['secret' => FakeGateway::TEST_SECRET],
    ]]]);
    $tenant = Owner::tenant((string) $acme->getTenantKey());
    DatabaseSettings::new()->put($tenant, 'egypay', 'route', ['backup', 'fake']);
    // The central application caps the primary for everyone (a locked value).
    DatabaseSettings::new()->put(Owner::central(), 'egypay', 'gateways', ['fake' => ['max_minor' => 5000]], true);

    $central = Payments::current()->scope(Scope::central());
    expect($central->checkoutRouted(CheckoutRequest::make(Money::egp(1000)))->payment->provider)->toBe('fake');

    $theirs = $central->scope($tenant->scope());
    expect($theirs->checkoutRouted(CheckoutRequest::make(Money::egp(1000)))->payment->provider)->toBe('backup');

    // Over the central cap: the primary is skipped.
    expect($central->checkoutRouted(CheckoutRequest::make(Money::egp(6000)))->payment->provider)->toBe('backup');
});
