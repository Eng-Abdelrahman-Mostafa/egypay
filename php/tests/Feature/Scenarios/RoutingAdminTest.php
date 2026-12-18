<?php

declare(strict_types=1);

use Egypay\Drivers\FakeGateway;
use Egypay\EgypayServiceProvider;
use Egypay\Money\Money;
use Egypay\Routing\Admin\AdminRequest;
use Egypay\Routing\CountrySignals;
use Egypay\Routing\RoutingContext;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;
use Symfony\Component\Console\Output\BufferedOutput;

/** `fake` takes Egyptian customers in EGP; `intl` (USD only) everyone else. */
const RA_RULES = <<<'JSON'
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

/** @param  array<string, string>  $extra */
function raArea(array $extra = []): void
{
    Runtime::boot($extra + [
        'EGYPAY_DRIVERS' => 'intl',
        'EGYPAY_INTL_DRIVER' => 'fake',
        'EGYPAY_INTL_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_INTL_CURRENCIES' => 'USD',
        'EGYPAY_FX_RATES' => 'USD:EGP=48.25',
        'EGYPAY_ROUTING_RULES' => RA_RULES,
    ]);
    Runtime::fake('fake');
    Runtime::fake('intl');
}

/** Run an artisan command: its exit code and everything it printed. @return array{0: int, 1: string} */
function raCommand(string $command): array
{
    $output = new BufferedOutput;
    $code = Artisan::call($command, [], $output);

    return [$code, $output->fetch()];
}

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

scenario('S-RULE-011', 'Routing commands simulate, validate and export', function () {
    raArea();
    [$code, $output] = raCommand('egypay:routing:simulate --amount 1000.00 --country DE');
    expect($code)->toBe(0)
        ->and($output)->toContain('rule world')
        ->and($output)->toContain('intl')
        ->and($output)->toContain('20.73 USD');
    [$code, $output] = raCommand('egypay:routing:simulate --amount 1000.00 --country EG --json');
    expect($code)->toBe(0)->and($output)->toContain('"route_rule": "egypt"');
    [$code, $output] = raCommand('egypay:routing:validate');
    expect($code)->toBe(0)->and($output)->toContain('central: ok');
    [$code, $output] = raCommand('egypay:routing:export');
    expect($code)->toBe(0)
        ->and($output)->toContain('current-route')
        ->and($output)->toContain('listed_then_configured');
    Runtime::shutdown();

    // A rule naming a gateway that doesn't exist fails validation.
    raArea(['EGYPAY_ROUTING_RULES' => '{"version": "1", "rules": [{"id": "x", "kind": "route",
        "then": {"gateways": [{"gateway": "nowhere"}]}}]}']);
    [$code, $output] = raCommand('egypay:routing:validate');
    expect($code)->not->toBe(0)->and($output)->toContain('unknown_gateway');
});

scenario('S-RULE-012', 'The routing admin routes are opt-in and gated', function () {
    // Off by default.
    raArea();
    $this->postJson('/egypay/routing/simulate', ['amount' => ['minor' => '100000', 'currency' => 'EGP']])->assertStatus(404);
    Runtime::shutdown();

    raArea(['EGYPAY_ROUTING_ADMIN_ROUTES' => 'true', 'EGYPAY_ROUTING_RULES_TABLE' => 'true']);
    // The application boots with the switch on: the provider registers its routes again.
    EgypayServiceProvider::routes((string) config('egypay.prefix'));
    $context = ['amount' => ['minor' => '100000', 'currency' => 'EGP'], 'country_signals' => ['explicit' => 'DE']];
    // On, but no gate: refused.
    $this->postJson('/egypay/routing/simulate', $context)->assertStatus(403);

    Runtime::egypay()->setRoutingAdminGate(fn (AdminRequest $request): ?string => $request->header('x-admin') === 'yes' ? 'ops' : null);
    $this->postJson('/egypay/routing/simulate', $context)->assertStatus(403);
    $admin = ['x-admin' => 'yes'];
    $decision = $this->postJson('/egypay/routing/simulate', $context, $admin)->assertStatus(200)->json();
    expect($decision['route_rule'])->toBe('world')
        ->and($decision['candidates'][0]['gateway'])->toBe('intl');

    $rules = $this->getJson('/egypay/routing/rules', $admin)->assertStatus(200)->json();
    expect($rules['rules'])->toHaveCount(2);

    // A rule with errors is refused and not stored.
    $report = $this->putJson('/egypay/routing/rules/promo', ['kind' => 'route', 'then' => ['gateways' => [['gateway' => 'nowhere']]]], $admin)
        ->assertStatus(422)->json();
    expect($report['errors'][0]['code'])->toBe('unknown_gateway')
        ->and(DB::table('payment_routing_rules')->where('rule_id', 'promo')->exists())->toBeFalse();

    // A good one is stored, with the gate's actor, and routes from then on.
    $this->putJson('/egypay/routing/rules/vip', [
        'kind' => 'route', 'priority' => '10',
        'when' => ['all' => [['attr' => 'customer.groups', 'op' => 'intersects', 'values' => ['vip']]]],
        'then' => ['gateways' => [['gateway' => 'fake']]],
    ], $admin)->assertStatus(200);
    expect(DB::table('payment_routing_rules')->where('rule_id', 'vip')->value('updated_by'))->toBe('ops');
    $vip = Runtime::payments()->simulate(new RoutingContext(Money::egp(100000), countrySignals: new CountrySignals(explicit: 'DE'), groups: ['vip']));
    expect($vip->routeRule)->toBe('vip');

    $this->call('POST', '/egypay/routing/validate', [], [], [], ['HTTP_X_ADMIN' => 'yes'])->assertStatus(200);
});
