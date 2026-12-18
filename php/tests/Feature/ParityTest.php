<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\EgypayServiceProvider;
use Egypay\Exceptions\EgypayException;
use Egypay\Fees\FeeRule;
use Egypay\Fees\FeeSchedule;
use Egypay\Fx\CachedRates;
use Egypay\Fx\CallbackRates;
use Egypay\Fx\Rate;
use Egypay\Fx\Rates;
use Egypay\Fx\RateSource;
use Egypay\Gateway\RefundRequest;
use Egypay\Gateway\StaticKeyStore;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Routing\Condition;
use Egypay\Routing\Picker;
use Egypay\Routing\RouteEntry;
use Egypay\Routing\RuleBuilder;
use Egypay\Routing\RuleSet;
use Egypay\Settings\CachedSettings;
use Egypay\Settings\EgypaySettings;
use Egypay\Settings\EnvSettings;
use Egypay\Settings\SettingsProvider;
use Egypay\Settings\SettingsProviders;
use Egypay\Settings\SettingValue;
use Egypay\Settings\StaticSettings;
use Egypay\Settings\TenantDataSettings;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Tenants;
use Illuminate\Cache\ArrayStore;
use Illuminate\Cache\Repository;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Route;
use Stancl\Tenancy\Database\Models\Tenant;

/*
 * Items of the reference implementation's public surface that the scenarios don't reach: settings
 * providers, key stores, fee quotes of stored payments, rate sources, the rule builder and the
 * service provider's switches.
 */

afterEach(function () {
    Carbon::setTestNow();
    Runtime::shutdown();
});

/** @param  array<string, SettingValue>  $values @return array<string, array{0: mixed, 1: bool}> */
function parityValues(array $values): array
{
    return array_map(fn (SettingValue $value) => [$value->value, $value->locked], $values);
}

test('EnvSettings reads central, locked and tenant values, JSON when it parses', function () {
    $env = EnvSettings::fromVars([
        'EGYPAY__CURRENCY' => 'SAR',
        'EGYPAY__ENABLED' => 'true',
        'EGYPAY__MAX' => '15',
        'EGYPAY__ROUTE' => '["paymob","fawry"]',
        'EGYPAY__NOTHING' => 'null',
        'EGYPAY__MODE' => 'test',
        'EGYPAY__LOCKED__MODE' => 'live',
        'EGYPAY__TENANT_ACME__CURRENCY' => 'USD',
        'EGYPAY__TENANT_ACME__MODE' => 'test',
        'EGYPAY_DEFAULT' => 'paymob',
        'OTHER__CURRENCY' => 'EUR',
    ]);

    expect(parityValues($env->load(Owner::central(), 'egypay')))->toBe([
        'currency' => ['SAR', false],
        'enabled' => [true, false],
        'max' => [15, false],
        'mode' => ['live', true],
        'nothing' => [null, false],
        'route' => [['paymob', 'fawry'], false],
    ])
        ->and(parityValues($env->load(Owner::tenant('acme'), 'egypay')))->toBe([
            'currency' => ['USD', false],
            'mode' => ['test', false],
        ])
        ->and($env->load(Owner::tenant('globex'), 'egypay'))->toBe([])
        ->and(parityValues($env->load(Owner::central(), 'other')))->toBe(['currency' => ['EUR', false]])
        ->and($env->name())->toBe('env');

    // A locked central value wins over the tenant's, whatever the variables' order.
    $merged = SettingsProviders::new()->with($env)->resolve(Owner::tenant('acme'), 'egypay');
    expect($merged['mode'])->toBe('live')
        ->and($merged['currency'])->toBe('USD');
    expect(EnvSettings::fromVars(['EGYPAY__LOCKED__MODE' => 'live', 'EGYPAY__MODE' => 'test'])->load(Owner::central(), 'egypay')['mode']->locked)->toBeTrue()
        ->and(EnvSettings::fromVars(['EGYPAY__MODE' => 'test', 'EGYPAY__LOCKED__MODE' => 'live'])->load(Owner::central(), 'egypay')['mode']->value)->toBe('live');
});

test('EnvSettings reads the process environment on every lookup', function () {
    putenv('EGYPAY__PARITY_PROBE=first');
    $env = EnvSettings::new();
    try {
        expect($env->load(Owner::central(), 'egypay')['parity_probe']->value)->toBe('first');
        putenv('EGYPAY__PARITY_PROBE=second');
        expect($env->load(Owner::central(), 'egypay')['parity_probe']->value)->toBe('second');
    } finally {
        putenv('EGYPAY__PARITY_PROBE');
    }
    expect($env->load(Owner::central(), 'egypay'))->not->toHaveKey('parity_probe');
});

test('CachedSettings reuses answers for the ttl, per owner and group', function () {
    $inner = new class implements SettingsProvider
    {
        public int $loads = 0;

        public function load(Owner $owner, string $group): array
        {
            $this->loads++;

            return ['n' => SettingValue::new($this->loads)];
        }

        public function name(): string
        {
            return 'counting';
        }
    };
    Carbon::setTestNow('2026-01-01 00:00:00');
    $cached = CachedSettings::new($inner)->ttl(30);

    expect($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(1)
        ->and($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(1)
        ->and($cached->load(Owner::tenant('7'), 'egypay')['n']->value)->toBe(2)
        ->and($cached->load(Owner::central(), 'other')['n']->value)->toBe(3)
        ->and($cached->name())->toBe('counting');

    Carbon::setTestNow('2026-01-01 00:00:29');
    expect($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(1);
    Carbon::setTestNow('2026-01-01 00:00:31');
    expect($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(4);

    $cached->forget(Owner::tenant('7'));
    expect($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(4)
        ->and($cached->load(Owner::tenant('7'), 'egypay')['n']->value)->toBe(5);
    $cached->forgetAll();
    expect($cached->load(Owner::central(), 'egypay')['n']->value)->toBe(6);
});

test('TenantDataSettings reads a tenant\'s data under the group', function () {
    Runtime::boot();
    $provider = TenantDataSettings::new();
    // Without tenancy registered, nobody has data.
    expect($provider->load(Owner::tenant('acme'), 'egypay'))->toBe([]);

    Tenants::install();
    $acme = Tenant::create(['egypay' => ['currency' => 'SAR', 'route' => ['fake']]]);
    $bare = Tenant::create();

    expect(parityValues($provider->load(Owner::tenant((string) $acme->getTenantKey()), 'egypay')))->toBe([
        'currency' => ['SAR', false],
        'route' => [['fake'], false],
    ])
        ->and($provider->load(Owner::tenant((string) $bare->getTenantKey()), 'egypay'))->toBe([])
        ->and($provider->load(Owner::tenant('no-such-tenant'), 'egypay'))->toBe([])
        ->and($provider->load(Owner::central(), 'egypay'))->toBe([])
        ->and($provider->name())->toBe('tenant_data');

    // Inside the tenant too, and layered by the default providers.
    $inside = Tenants::run($acme, fn () => SettingsProviders::defaults()->resolve(Owner::current(), 'egypay'));
    expect($inside)->toBe(['currency' => 'SAR', 'route' => ['fake']]);
});

test('the service provider binds the default settings providers unless the application binds its own', function () {
    expect(app(SettingsProviders::class)->names())->toBe(['tenant_data'])
        ->and(SettingsProviders::defaults()->names())->toBe(['tenant_data']);

    Runtime::boot();
    app()->instance(SettingsProviders::class, SettingsProviders::new()->with(
        StaticSettings::new()->set(Owner::central(), EgypaySettings::GROUP, 'default', 'backup'),
    ));
    expect(EgypaySettings::current(Owner::central())->default)->toBe('backup')
        ->and(EgypaySettings::current()->owner->isCentral())->toBeTrue();
});

test('StaticKeyStore serves keys from memory and refuses unknown URLs', function () {
    $empty = StaticKeyStore::new();
    $keys = $empty->with('https://api.sandbox.paypal.com/v1/notifications/certs/CERT-1', 'PEM');

    expect($keys->fetch('https://api.sandbox.paypal.com/v1/notifications/certs/CERT-1'))->toBe('PEM');
    $error = Runtime::fails('http', fn () => $keys->fetch('https://api.sandbox.paypal.com/v1/notifications/certs/CERT-2'));
    expect($error->details['driver'])->toBe('paypal')
        ->and($error->getMessage())->toContain('no key for https://api.sandbox.paypal.com/v1/notifications/certs/CERT-2');
    Runtime::fails('http', fn () => $empty->fetch('https://api.sandbox.paypal.com/v1/notifications/certs/CERT-1'));
});

test('FeeSchedule::quotePayment quotes what a stored payment collected', function () {
    Runtime::boot();
    $fake = Runtime::fake();
    $fees = FeeSchedule::new()->gateway(FeeRule::percentBps(250)->plusFixed(100))->commission(FeeRule::percentBps(1000));
    $payments = Runtime::payments();
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(10000)))->payment->reference;

    $unpaid = $fees->quotePayment($payments->findOrFail($reference));
    expect($unpaid->toArray())->toBe($fees->quote('fake', Money::egp(0))->toArray());

    $fake->setStatus($reference, PaymentStatus::Paid);
    $payments->sync($reference);
    $payments->refund($reference, new RefundRequest(Money::egp(4000)));
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded);

    $quote = $fees->quotePayment($payment);
    expect($quote->gross->minor)->toBe(6000)
        ->and($quote->toArray())->toBe($fees->quote('fake', Money::egp(6000), $payment->method?->kind())->toArray())
        ->and($fees->quotePayment($payment, true)->toArray())->toBe($fees->quote('fake', Money::egp(6000), $payment->method?->kind(), true)->toArray());
});

test('CallbackRates turns any rate provider into a rate source', function () {
    $egp = Currency::of('EGP');
    $usd = Currency::of('USD');
    $calls = [];
    $answers = [
        'USD:EGP' => '48.25',
        'SAR:EGP' => 13.1,
        'EUR:EGP' => ['rate' => '52.5', 'per' => '1', 'on' => '2026-01-01', 'provider' => 'central-bank'],
        'GBP:EGP' => Rate::new('GBP', 'EGP', '61', '1')->provider('given'),
    ];
    $rates = CallbackRates::from(function (string $from, string $to, string $on) use (&$calls, $answers) {
        $calls[] = "{$from}:{$to}@{$on}";

        return $answers["{$from}:{$to}"] ?? null;
    });

    expect($rates->rate($egp, $egp, '2026-01-02'))->toEqual(Rate::identity($egp))
        ->and($calls)->toBe([]);
    $usdRate = $rates->rate($usd, $egp, '2026-01-02');
    expect([$usdRate?->rate, $usdRate?->per, $usdRate?->on, $usdRate?->provider])->toBe(['48.25', '1', null, 'callback'])
        ->and($usdRate?->ratio())->toBe(['193', '4'])
        ->and($rates->rate(Currency::of('SAR'), $egp, '2026-01-02')?->rate)->toBe('13.1');
    $eur = $rates->rate(Currency::of('EUR'), $egp, '2026-01-02');
    expect([$eur?->rate, $eur?->on, $eur?->provider])->toBe(['52.5', '2026-01-01', 'central-bank'])
        ->and($rates->rate(Currency::of('GBP'), $egp, '2026-01-02')?->provider)->toBe('given')
        ->and($rates->rate($egp, $usd, '2026-01-02'))->toBeNull()
        ->and($calls)->toContain('USD:EGP@2026-01-02');

    // Registered like any source.
    expect((new Rates($rates))->rate($usd, $egp, '2026-01-02')?->rate)->toBe('48.25');

    // A failing provider is a framework error; egypay's own errors pass through.
    $broken = new CallbackRates(fn () => throw new RuntimeException('rate service down'));
    $error = Runtime::fails('framework', fn () => $broken->rate($usd, $egp, '2026-01-02'));
    expect($error->getMessage())->toBe('exchange rate USD→EGP: rate service down');
    Runtime::fails('fx', fn () => (new CallbackRates(fn () => throw EgypayException::fx('rate_unavailable')))->rate($usd, $egp, '2026-01-02'));
    Runtime::fails('framework', fn () => (new CallbackRates(fn () => true))->rate($usd, $egp, '2026-01-02'));
});

test('CachedRates reuses a found rate through the Laravel cache', function () {
    $egp = Currency::of('EGP');
    $usd = Currency::of('USD');
    $inner = new class implements RateSource
    {
        public int $calls = 0;

        public function rate(Currency $from, Currency $to, string $on): ?Rate
        {
            $this->calls++;

            return $from->code === 'USD' ? new Rate($from, $to, '48.25', '1', $on, 'upstream') : null;
        }
    };
    $cache = new Repository(new ArrayStore);
    $rates = new CachedRates($inner, 600, $cache);

    $first = $rates->rate($usd, $egp, '2026-01-02');
    $second = $rates->rate($usd, $egp, '2026-01-02');
    expect($inner->calls)->toBe(1)
        ->and($second)->toEqual($first)
        ->and([$second?->rate, $second?->on, $second?->provider])->toBe(['48.25', '2026-01-02', 'upstream']);

    $rates->rate($usd, $egp, '2026-01-03');
    expect($inner->calls)->toBe(2);
    // Misses are asked again.
    $rates->rate($egp, $usd, '2026-01-02');
    $rates->rate($egp, $usd, '2026-01-02');
    expect($inner->calls)->toBe(4)
        ->and($rates->rate($egp, $egp, '2026-01-02'))->toEqual(Rate::identity($egp))
        ->and($inner->calls)->toBe(4);
});

test('the rule builder builds the same rule set as its JSON document', function () {
    $built = RuleSet::builder()
        ->route('egypt-local', fn (RuleBuilder $rule) => $rule->priority(100)
            ->when(Condition::attr('customer.country')->eq('EG'))
            ->gateway('paymob', fn (RouteEntry $entry) => $entry->methods(['card', 'wallet']))
            ->gateway('fawry'))
        ->route('rest-of-world', fn (RuleBuilder $rule) => $rule->priority(10)
            ->when(Condition::attr('customer.country')->exists())
            ->gateway('stripe', fn (RouteEntry $entry) => $entry->currency('USD')->label('Card'))
            ->picker(Picker::Listed))
        ->constrain('no-bnpl-for-top-ups', fn (RuleBuilder $rule) => $rule
            ->when(Condition::attr('purpose')->eq('top_up'))
            ->denyMethods(['bnpl'])
            ->tags(['top-up'])
            ->locked())
        ->build();

    $document = RuleSet::fromValue(Json::decodeObjects(<<<'JSON'
        {"version": "1", "rules": [
          {"id": "egypt-local", "kind": "route", "priority": 100,
           "when": {"attr": "customer.country", "op": "eq", "value": "EG"},
           "then": {"gateways": [{"gateway": "paymob", "methods": ["card", "wallet"]}, {"gateway": "fawry"}]}},
          {"id": "rest-of-world", "kind": "route", "priority": 10,
           "when": {"attr": "customer.country", "op": "exists"},
           "then": {"gateways": [{"gateway": "stripe", "currency": "USD", "label": "Card"}], "picker": "listed"}},
          {"id": "no-bnpl-for-top-ups", "kind": "constrain", "locked": true,
           "when": {"attr": "purpose", "op": "eq", "value": "top_up"},
           "then": {"deny_methods": ["bnpl"], "tags": ["top-up"]}}
        ]}
        JSON));

    expect($built->rules)->toHaveCount(3)
        ->and($built->toJson())->toBe($document->toJson());

    expect(Condition::attr('customer.groups')->intersects(['vip'])->toValue())
        ->toEqual((object) ['attr' => 'customer.groups', 'op' => 'intersects', 'values' => ['vip']])
        ->and(Condition::attr('customer.returning')->is(true)->toValue())
        ->toEqual((object) ['attr' => 'customer.returning', 'op' => 'eq', 'value' => true]);

    // The shape is checked.
    Runtime::fails('config', fn () => RuleSet::builder()->route('Not An Id', fn (RuleBuilder $rule) => $rule->gateway('paymob'))->build());
});

test('the service provider can leave the routes to the application', function () {
    expect(Route::has('egypay.webhook'))->toBeTrue();
    EgypayServiceProvider::ignoreRoutes();
    try {
        $this->refreshApplication();
        expect(Route::has('egypay.webhook'))->toBeFalse()
            ->and(Route::has('egypay.callback'))->toBeFalse();
        EgypayServiceProvider::routes('payments');
        app('router')->getRoutes()->refreshNameLookups();
        expect(Route::has('egypay.webhook'))->toBeTrue();
    } finally {
        EgypayServiceProvider::ignoreRoutes(false);
        $this->refreshApplication();
    }
    expect(Route::has('egypay.webhook'))->toBeTrue();
});

test('a removed EGYPAY_DB_CONNECTION is reported, not read', function () {
    Log::spy();
    $message = 'EGYPAY_DB_CONNECTION is no longer read (egypay 0.2): payment rows follow EGYPAY_STORAGE (central or scoped); see the upgrade guide';

    expect(EgypayServiceProvider::warnAboutRemovedEnv(fn (string $name) => $name === 'EGYPAY_DB_CONNECTION' ? 'tenant' : null))->toBe([$message])
        ->and(EgypayServiceProvider::warnAboutRemovedEnv(fn (string $name) => $name === 'EGYPAY_DB_CONNECTION' ? '' : null))->toBe([])
        ->and(EgypayServiceProvider::warnAboutRemovedEnv(fn () => null))->toBe([]);
    Log::shouldHaveReceived('warning')->once()->with($message);
});
