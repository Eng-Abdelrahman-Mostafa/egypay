<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Drivers\FakeGateway;
use Egypay\Fx\Rates;
use Egypay\Fx\StaticRates;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Routing\CountrySignals;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\RuleSet;
use Egypay\Routing\RuleSources;
use Egypay\Routing\Selection;
use Egypay\Routing\StaticRules;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;
use Illuminate\Testing\TestResponse;

/** `fake` takes Egyptian customers in EGP; `intl` (a fake that only takes USD) everyone else. */
const RR_RULES = <<<'JSON'
{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}
JSON;

/** The area gateways: `fake` and `intl` (USD only), rate USD:EGP=48.25. @param  array<string, string>  $extra */
function rrArea(array $extra = []): void
{
    Runtime::boot($extra + [
        'EGYPAY_DRIVERS' => 'intl',
        'EGYPAY_INTL_DRIVER' => 'fake',
        'EGYPAY_INTL_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_INTL_CURRENCIES' => 'USD',
        'EGYPAY_FX_RATES' => 'USD:EGP=48.25',
    ]);
    Runtime::fake('fake');
    Runtime::fake('intl');
}

function rrRulesArea(): void
{
    rrArea(['EGYPAY_ROUTING_RULES' => RR_RULES]);
}

function rrOrder(int $minor, ?string $country): CheckoutRequest
{
    $request = CheckoutRequest::make(Money::egp($minor));
    $request->customer->country = $country;

    return $request;
}

function rrUsd(int $minor): Money
{
    return new Money($minor, Currency::of('USD'));
}

function rrPost(object $test, string $uri, IncomingRequest $request): TestResponse
{
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

scenario('S-RULE-001', 'An Egyptian customer pays the local gateway in EGP', function () {
    rrRulesArea();
    $started = Runtime::payments()->checkoutRouted(rrOrder(100000, 'EG'));
    expect($started->payment->provider)->toBe('fake')
        ->and($started->payment->amount)->toEqual(Money::egp(100000))
        ->and($started->payment->baseAmount)->toBeNull()
        ->and($started->payment->routingRule)->toBe('egypt')
        ->and($started->intent->country)->toBe('EG')
        ->and($started->intent->rulesHash)->not->toBeNull();
    Runtime::fake('fake')->assertCheckoutCount(1);
    Runtime::fake('intl')->assertCheckoutCount(0);
});

scenario('S-RULE-002', 'A foreign customer pays in USD at the locked rate; a webhook in the wrong currency never settles', function () {
    rrRulesArea();
    $payments = Runtime::payments();
    $payment = $payments->checkoutRouted(rrOrder(100000, 'de'))->payment;
    // 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
    expect($payment->provider)->toBe('intl')
        ->and($payment->amount)->toEqual(rrUsd(2073))
        ->and($payment->baseAmount)->toEqual(Money::egp(100000))
        ->and($payment->fxQuoteId)->not->toBeNull()
        ->and($payment->routingRule)->toBe('world');
    Runtime::fake('fake')->assertCheckoutCount(0);

    rrPost($this, '/egypay/webhooks/intl', FakeGateway::paidWebhook($payment->reference, $payment->amount))->assertStatus(200);
    expect($payments->findOrFail($payment->reference)->status)->toBe(PaymentStatus::Paid);

    // Another foreign order, answered with the intent's EGP amount: a mismatch.
    $other = $payments->checkoutRouted(rrOrder(50000, 'FR'))->payment;
    rrPost($this, '/egypay/webhooks/intl', FakeGateway::paidWebhook($other->reference, Money::egp(50000)));
    expect($payments->findOrFail($other->reference)->status)->not->toBe(PaymentStatus::Paid);
});

scenario('S-RULE-003', 'The rate stays locked on the intent', function () {
    rrRulesArea();
    $payments = Runtime::payments();
    $intl = fn (array $options) => array_values(array_filter($options, fn ($o) => $o->gateway === 'intl'))[0];
    $intent = $payments->createIntent(rrOrder(100000, 'US')->idempotencyKey('order-7'));
    $usd = $intl($payments->options($intent->reference));
    expect($usd->total)->toEqual(rrUsd(2073))
        ->and($usd->baseAmount)->toEqual(Money::egp(100000))
        ->and($usd->rate)->not->toBeNull();

    // The rate source moves; the intent keeps its quote.
    Runtime::egypay()->setRates(new Rates(StaticRates::parse('USD:EGP=50')));
    expect($intl($payments->options($intent->reference))->total)->toEqual(rrUsd(2073));
    $decision = $payments->decision($intent->reference);
    expect($decision->routeRule)->toBe('world')
        ->and($decision->candidate('intl')->quote)->not->toBeNull();

    // A fresh intent gets the new rate.
    $other = $payments->createIntent(rrOrder(100000, 'US'));
    expect($intl($payments->options($other->reference))->total)->toEqual(rrUsd(2000));
});

scenario('S-RULE-004', 'An unknown country takes the default route', function () {
    rrRulesArea();
    $payments = Runtime::payments();
    $started = $payments->checkoutRouted(rrOrder(100000, null));
    expect($started->payment->provider)->toBe('fake')
        ->and($started->payment->routingRule)->toBeNull();
    Runtime::fake('fake')->assertCheckoutCount(1);
    Runtime::fake('intl')->assertCheckoutCount(0);
    $decision = $payments->decision($started->intent->reference);
    expect($decision->country->value)->toBeNull();
    foreach ($decision->steps as $step) {
        expect($step->matched)->toBeFalse();
    }
});

scenario('S-RULE-005', 'Execute refuses a gateway the decision does not offer', function () {
    rrArea(['EGYPAY_ROUTING_RULES' => '{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }']);
    $payments = Runtime::payments();
    $intent = $payments->createIntent(rrOrder(10000, 'EG'));
    $error = Runtime::fails('not_allowed', fn () => $payments->execute($intent->reference, Selection::of('intl')));
    expect($error->webhookStatus())->toBe(403);
    Runtime::fake('intl')->assertCheckoutCount(0);
    // The picker shows it as unavailable, with the rule.
    $denied = array_values(array_filter($payments->options($intent->reference), fn ($o) => $o->gateway === 'intl'))[0];
    expect($denied->available)->toBeFalse()
        ->and($denied->reason)->toBe('denied_by:no-intl-for-egypt');
    expect($payments->execute($intent->reference, Selection::of('fake'))->payment->provider)->toBe('fake');
});

scenario('S-RULE-006', "A locked central rule beats the tenant's rules", function () {
    rrArea();
    $central = RuleSet::fromJson('{ "version": "1", "rules": [
        { "id": "sanctions", "kind": "constrain", "locked": true,
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
          "then": { "deny": ["intl"] } },
        { "id": "world", "kind": "route",
          "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
          "then": { "gateways": [ { "gateway": "fake" } ] } } ] }');
    // The tenant replaces both: the unlocked route is theirs, the locked rule stays.
    $tenant = RuleSet::fromJson('{ "version": "1", "rules": [
        { "id": "sanctions", "enabled": false },
        { "id": "world", "kind": "route",
          "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
          "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }');
    $egypay = Runtime::egypay();
    $egypay->setRulesSources((new RuleSources)->with((new StaticRules)->central($central)->tenant('7', $tenant)));
    // The tenant's own merchant accounts.
    $egypay->resolveCredentialsWith(fn (Owner $owner, string $name, EgypayConfig $base): DriverConfig => $base->driver($name)->credential('secret', FakeGateway::TEST_SECRET));
    $payments = $egypay->payments(Scope::tenant(7));

    // A German customer follows the tenant's route.
    $german = $payments->checkoutRouted(rrOrder(50000, 'DE'));
    expect($german->payment->provider)->toBe('intl')
        ->and($german->payment->amount->currency->code)->toBe('USD');

    // An American one can't use intl: the locked central constraint still applies.
    $american = $payments->checkoutRouted(rrOrder(50000, 'US'));
    expect($american->payment->provider)->toBe('fake');
    $decision = $payments->decision($american->intent->reference);
    expect($decision->constraints)->toBe(['sanctions']);
    $dropped = array_filter($decision->dropped, fn ($c) => $c->gateway === 'intl' && $c->reason === 'denied_by:sanctions');
    expect($dropped)->not->toBeEmpty();
    Runtime::fake('intl')->assertCheckoutCount(1);
    Runtime::fake('fake')->assertCheckoutCount(1);
    // Validation tells the tenant its switch-off was ignored.
    $warned = array_filter($payments->validateRoutingRules()->warnings, fn ($w) => $w->code === 'locked_override_ignored' && $w->rule === 'sanctions');
    expect($warned)->not->toBeEmpty();
});

scenario('S-RULE-007', 'An intent opened before any rule is decided when used', function () {
    rrArea();
    $payments = Runtime::payments();
    $intent = $payments->createIntent(rrOrder(100000, 'FR'));
    expect($intent->rulesHash)->toBeNull()
        ->and($payments->decision($intent->reference))->toBeNull();

    // Rules arrive; the open intent is decided the next time it is used.
    Runtime::egypay()->setRulesSources((new RuleSources)->with((new StaticRules)->central(RuleSet::fromJson(RR_RULES))));
    $available = array_filter($payments->options($intent->reference), fn ($o) => $o->gateway === 'intl' && $o->available);
    expect($available)->not->toBeEmpty();
    $stored = $payments->intent($intent->reference);
    expect($stored->country)->toBe('FR')
        ->and($stored->rulesHash)->not->toBeNull();
    expect($payments->execute($intent->reference, Selection::of('intl'))->payment->amount)->toEqual(rrUsd(2073));
});

scenario('S-RULE-008', 'Simulate explains without storing', function () {
    rrRulesArea();
    $context = new RoutingContext(Money::egp(100000), countrySignals: new CountrySignals(explicit: 'SA'));
    $decision = Runtime::payments()->simulate($context);
    expect($decision->routeRule)->toBe('world');
    $candidate = $decision->candidate('intl');
    expect($candidate->amount)->toEqual(rrUsd(2073))
        ->and($candidate->quote)->toBeNull()
        ->and($decision->trace()['route']['rule'])->toBe('world');
});

scenario('S-RULE-009', 'Unreadable configured rules fail closed', function () {
    rrArea(['EGYPAY_ROUTING_RULES' => '{ not json']);
    Runtime::fails('config', fn () => Runtime::payments()->checkoutRouted(rrOrder(10000, 'EG')));
    Runtime::fake('fake')->assertCheckoutCount(0);
    Runtime::fake('intl')->assertCheckoutCount(0);
});

scenario('S-RULE-010', 'A base-currency refund takes the proportional share', function () {
    rrRulesArea();
    $payments = Runtime::payments();
    $payment = $payments->checkoutRouted(rrOrder(100000, 'GB'))->payment;
    expect($payment->amount)->toEqual(rrUsd(2073));
    rrPost($this, '/egypay/webhooks/intl', FakeGateway::paidWebhook($payment->reference, $payment->amount))->assertStatus(200);
    // A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
    $first = $payments->refundInBase($payment->reference, Money::egp(33333), new RefundRequest(Money::egp(0)));
    expect($first->amountMinor)->toBe(691)
        ->and($first->currency)->toBe('USD')
        ->and($first->baseAmountMinor)->toBe(33333);
    $rest = $payments->refundInBase($payment->reference, Money::egp(66667), new RefundRequest(Money::egp(0)));
    expect($rest->amountMinor)->toBe(1382)
        ->and($first->amountMinor + $rest->amountMinor)->toBe(2073);
});
