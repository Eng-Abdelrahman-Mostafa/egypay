<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\Storage;
use Egypay\Credentials\TenantCredentials;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\PaymentSucceeded;
use Egypay\Events\WebhookRejected;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Tenants;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\Event;
use Illuminate\Testing\TestResponse;

beforeEach(function () {
    Runtime::boot();
    Tenants::install();
});
afterEach(fn () => Runtime::shutdown());

function tenantSigned(string $secret, string $reference, int $minor): IncomingRequest
{
    return FakeGateway::webhook($secret, ['event_id' => "evt_{$reference}", 'reference' => $reference, 'status' => 'paid', 'amount_minor' => $minor, 'currency' => 'EGP']);
}

function postTenant(object $test, string $uri, IncomingRequest $request): TestResponse
{
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

scenario('S-TEN-001', 'Each tenant is verified with its own secret and sees only its payments', function () {
    $acme = Tenants::create('acme-secret');
    $globex = Tenants::create('globex-secret');
    Runtime::fake();

    $started = Tenants::run($acme, fn () => Payments::current()->checkout('fake', CheckoutRequest::make(Money::egp(9000))));
    $reference = $started->payment->reference;
    expect($started->payment->tenantId)->toBe((string) $acme->getTenantKey());
    $acmeUrl = "/egypay/webhooks/fake/{$acme->getTenantKey()}";
    $globexUrl = "/egypay/webhooks/fake/{$globex->getTenantKey()}";
    expect(Tenants::run($acme, fn () => Payments::current()->webhookUrl('fake')))->toBe("https://shop.test{$acmeUrl}");

    postTenant($this, $acmeUrl, tenantSigned(FakeGateway::TEST_SECRET, $reference, 9000))->assertStatus(401);
    postTenant($this, $acmeUrl, tenantSigned('globex-secret', $reference, 9000))->assertStatus(401);
    expect(Runtime::dispatched(WebhookRejected::class))->toHaveCount(2);

    postTenant($this, $globexUrl, tenantSigned('globex-secret', $reference, 9000))->assertStatus(200);
    expect(Runtime::dispatched(PaymentSucceeded::class))->toBeEmpty();
    postTenant($this, '/egypay/webhooks/fake', tenantSigned(FakeGateway::TEST_SECRET, $reference, 9000))->assertStatus(200);
    expect(Runtime::dispatched(PaymentSucceeded::class))->toBeEmpty();

    postTenant($this, $acmeUrl, tenantSigned('acme-secret', $reference, 9000))->assertStatus(200);
    expect(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(1)
        ->and(Tenants::run($acme, fn () => Payments::current()->findOrFail($reference)->status))->toBe(PaymentStatus::Paid);

    postTenant($this, '/egypay/webhooks/fake/999999', tenantSigned('acme-secret', $reference, 9000))->assertStatus(404);
});

scenario('S-TEN-002', 'A tenant without settings never falls back to the central account', function () {
    $bare = Tenants::create();
    [$strict, $shared] = Tenants::run($bare, function () {
        $config = Runtime::egypay()->config();
        $owner = Owner::current();

        return [(new TenantCredentials)->resolve($owner, 'fake', $config), (new TenantCredentials)->fallbackToCentral()->resolve($owner, 'fake', $config)];
    });
    Runtime::fails('not_configured', fn () => $strict->secret('secret'));
    expect($shared->secret('secret'))->toBe(FakeGateway::TEST_SECRET);

    postTenant($this, "/egypay/webhooks/fake/{$bare->getTenantKey()}", tenantSigned(FakeGateway::TEST_SECRET, 'pay_x', 100))->assertStatus(401);
});

scenario('S-BEHALF-001', 'A payment collected for a tenant is mirrored and announced in its scope', function () {
    $seen = [];
    Event::listen(PaymentSucceeded::class, function (PaymentSucceeded $event) use (&$seen): void {
        $seen[] = [$event->payment->tenantId, TenancyBridge::currentTenantId()];
    });
    $acme = Tenants::create();
    $acmeId = (string) $acme->getTenantKey();
    Runtime::fake();
    $central = Payments::current()->scope(Scope::central());
    $started = $central->checkout('fake', CheckoutRequest::make(Money::egp(40000))->onBehalfOf($acmeId));
    $reference = $started->payment->reference;
    expect($started->payment->beneficiaryId)->toBe($acmeId);

    $theirs = $central->scope(Scope::tenant($acmeId));
    $mirror = $theirs->findOrFail($reference);
    expect($mirror->isMirror())->toBeTrue()
        ->and($mirror->status)->toBe(PaymentStatus::Pending)
        ->and($mirror->mirrorOf)->toBe($reference);

    $webhooks = new Webhooks($central);
    expect($webhooks->handle('fake', FakeGateway::paidWebhook($reference, Money::egp(40000)))->status)->toBe(200)
        ->and($central->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and($theirs->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);
    sort($seen);
    expect($seen)->toBe([['', null], [$acmeId, $acmeId]]);

    expect((new Webhooks($theirs))->handle('fake', FakeGateway::paidWebhook($reference, Money::egp(40000)))->status)->toBe(401);
    Runtime::fails('invalid_state', fn () => $theirs->refund($reference, new RefundRequest(Money::egp(100))));
    Runtime::fails('invalid_state', fn () => $theirs->mark($reference, PaymentStatus::Refunded, 'no'));

    Runtime::fake()->setStatus($reference, PaymentStatus::Paid);
    $central->refund($reference, new RefundRequest(Money::egp(40000)));
    expect($theirs->findOrFail($reference)->status)->toBe(PaymentStatus::Refunded);
});

scenario('S-BEHALF-002', 'Only the central application collects, and only for real tenants', function () {
    $acme = Tenants::create();
    Runtime::fake();
    $central = Payments::current()->scope(Scope::central());
    Runtime::fails('not_found', fn () => $central->checkout('fake', CheckoutRequest::make(Money::egp(1000))->onBehalfOf('999999')));
    Runtime::fails('invalid_request', fn () => $central->scope(Scope::tenant((string) $acme->getTenantKey()))
        ->checkout('fake', CheckoutRequest::make(Money::egp(1000))->onBehalfOf((string) $acme->getTenantKey())));
});

scenario('S-TEN-005', 'Storage comes from the environment', function () {
    Runtime::configure(['EGYPAY_STORAGE' => 'scoped']);
    expect(Runtime::egypay()->config()->storage)->toBe(Storage::Scoped);
});

scenario('S-TEN-006', 'Central storage is the default', function () {
    Runtime::configure();
    expect(Runtime::egypay()->config()->storage)->toBe(Storage::Central);
});
