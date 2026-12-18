<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\Mode;
use Egypay\Credentials\SettingsCredentialsResolver;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Drivers\FakeGateway;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Settings\CredentialMap;
use Egypay\Settings\DatabaseSettings;
use Egypay\Settings\SettingsCredentials;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Support\Paths;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Tenants;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;

// The area setup: tenancy on one shared database with the settings table; secrets encrypted with
// the application key of the laravel crypt vectors.
beforeEach(function () {
    Runtime::boot();
    Tenants::install();
});
afterEach(fn () => Runtime::shutdown());

/** The laravel crypt vectors' application key (the test application runs with it). */
function settingsCredentialsCrypt(): LaravelCrypt
{
    $fixture = json_decode(Paths::fixture('laravel-crypt.json'), true);
    expect(config('app.key'))->toBe($fixture['app_key']);

    return LaravelCrypt::new($fixture['app_key']);
}

/** `fake` reads its account from settings group payment_gateway_fake. */
function settingsCredentialsUseFakeMap(): void
{
    Runtime::egypay()->resolveCredentialsWith(new SettingsCredentialsResolver(SettingsCredentials::new(DatabaseSettings::new())->map(
        'fake',
        CredentialMap::new('payment_gateway_fake')
            ->encrypted('secret', 'webhook_secret')
            ->field('label', 'display_name')
            ->modeField('environment')
            ->enabledField('is_active'),
    )));
}

function settingsCredentialsPut(Owner $owner, string $name, mixed $value): void
{
    DatabaseSettings::new()->put($owner, 'payment_gateway_fake', $name, $value);
}

scenario('S-SET-001', 'Central and tenant accounts come from their own settings rows', function () {
    $acme = Tenants::create();
    $tenant = Owner::tenant((string) $acme->getTenantKey());
    Runtime::fake();
    settingsCredentialsUseFakeMap();
    $crypt = settingsCredentialsCrypt();

    // The admin screens wrote these (secrets encrypted with the application key).
    settingsCredentialsPut(Owner::central(), 'webhook_secret', $crypt->encrypt(FakeGateway::TEST_SECRET));
    settingsCredentialsPut(Owner::central(), 'environment', 'sandbox');
    settingsCredentialsPut(Owner::central(), 'is_active', true);
    // Written with `Crypt::encryptString` (no PHP serialization): read as is.
    settingsCredentialsPut($tenant, 'webhook_secret', $crypt->encryptString('acme-secret'));
    settingsCredentialsPut($tenant, 'environment', 'production');
    settingsCredentialsPut($tenant, 'is_active', '1');
    settingsCredentialsPut($tenant, 'display_name', 'Acme cards');
    // Each owner has its own rows in the shared table.
    expect(DB::table('settings')->count())->toBe(7);

    $central = Payments::current()->scope(Scope::central());
    $theirs = $central->scope($tenant->scope());
    $driver = $theirs->driverFor($tenant, 'fake');
    expect($driver->config()->mode)->toBe(Mode::Live)
        ->and($driver->config()->mode->isLive())->toBeTrue()
        ->and($driver->config()->label())->toBe('Acme cards')
        ->and($central->driverFor(Owner::central(), 'fake')->config()->mode->isLive())->toBeFalse();

    $mine = $central->checkout('fake', CheckoutRequest::make(Money::egp(1000)))->payment->reference;
    $acmePayment = $theirs->checkout('fake', CheckoutRequest::make(Money::egp(2000)))->payment->reference;

    // Each webhook verifies with its owner's secret only.
    $crossed = (new Webhooks($theirs))->handle('fake', FakeGateway::paidWebhook($acmePayment, Money::egp(2000)));
    expect($crossed->status)->toBe(401);
    $signed = FakeGateway::webhook('acme-secret', ['reference' => $acmePayment, 'status' => 'paid', 'amount_minor' => 2000, 'currency' => 'EGP']);
    expect((new Webhooks($theirs))->handle('fake', $signed)->status)->toBe(200)
        ->and($theirs->findOrFail($acmePayment)->status)->toBe(PaymentStatus::Paid)
        ->and((new Webhooks($central))->handle('fake', FakeGateway::paidWebhook($mine, Money::egp(1000)))->status)->toBe(200)
        ->and($central->findOrFail($mine)->status)->toBe(PaymentStatus::Paid);

    // Switched off in the admin: no new checkouts.
    settingsCredentialsPut($tenant, 'is_active', false);
    Runtime::fails('unavailable', fn () => $theirs->checkout('fake', CheckoutRequest::make(Money::egp(3000))));

    // A plaintext value where a ciphertext belongs is a configuration error, not a key.
    settingsCredentialsPut($tenant, 'webhook_secret', 'not-encrypted');
    Runtime::fails('config', fn () => $theirs->driverFor($tenant, 'fake'));
});

scenario('S-SET-004', 'MyFatoorah credentials come from the settings table', function () {
    $group = 'payment_gateway_myfatoorah';
    Runtime::egypay()->resolveCredentialsWith(new SettingsCredentialsResolver(SettingsCredentials::new(DatabaseSettings::new())->map(
        'myfatoorah',
        CredentialMap::new($group)
            ->encrypted('api_key', 'token')
            ->encrypted('webhook_secret', 'webhook_secret')
            ->field('country', 'country')
            ->modeField('environment')
            ->enabledField('is_active'),
    )));
    $crypt = settingsCredentialsCrypt();
    $settings = DatabaseSettings::new();
    foreach ([
        'token' => $crypt->encrypt('mf-token'),
        'webhook_secret' => $crypt->encrypt('mf-secret'),
        'country' => 'SAU',
        'environment' => 'production',
        'is_active' => true,
    ] as $name => $value) {
        $settings->put(Owner::central(), $group, $name, $value);
    }

    $config = Payments::current()->scope(Scope::central())->driverFor(Owner::central(), 'myfatoorah')->config();
    expect($config->mode->isLive())->toBeTrue()
        ->and($config->get('country'))->toBe('SAU')
        ->and($config->secret('api_key'))->toBe('mf-token')
        ->and($config->secret('webhook_secret'))->toBe('mf-secret')
        ->and($config->isEnabled())->toBeTrue();
});
