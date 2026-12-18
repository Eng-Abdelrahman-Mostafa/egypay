<?php

declare(strict_types=1);

/*
 * One provider race worker: boots the package against the test database named in the job file,
 * answers the provider's API from the job's stubs, shares the parent's file cache, waits at the
 * barrier, performs one operation and prints its outcome as JSON. The events it dispatches and the
 * HTTP requests it sends are appended to the shared sink files.
 *
 * Usage: php provider_worker.php <job.json>
 */

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Config\EgypayConfig;
use Egypay\Egypay;
use Egypay\EgypayServiceProvider;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\Tests\Support\ProviderRace;
use Egypay\Tests\Support\Providers;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\Http;
use Orchestra\Testbench\Foundation\Application;

require dirname(__DIR__, 2).'/vendor/autoload.php';

/** @var array{connection: array<string, mixed>, egypay: array<string, mixed>, cache: string, stubs: list<array{0: string, 1: int, 2: string}>, paypal_keys: bool, barrier: string, index: int, events: string, requests: string, op: string, args: array<string, mixed>} $job */
$job = json_decode((string) file_get_contents($argv[1]), true, 512, JSON_THROW_ON_ERROR);

$app = Application::create(options: ['extra' => ['providers' => [EgypayServiceProvider::class]]]);
$app['config']->set('app.key', 'base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=');
$app['config']->set('database.connections.worker', $job['connection']);
$app['config']->set('database.default', 'worker');
$app['config']->set('cache.stores.race', ['driver' => 'file', 'path' => $job['cache']]);
$app['config']->set('cache.default', 'race');
$app['config']->set('queue.default', 'sync');
$app['config']->set('egypay', $job['egypay']);
$app->forgetInstance(EgypayConfig::class);
$app->forgetInstance(Egypay::class);
DB::setDefaultConnection('worker');
DB::connection('worker')->getPdo();
Cache::setDefaultDriver('race');

foreach (Runtime::EVENTS as $class) {
    Event::listen($class, function (object $event) use ($job): void {
        $payment = property_exists($event, 'payment') ? $event->payment : null;
        $line = json_encode(['event' => $event::class, 'reference' => $payment?->reference])."\n";
        file_put_contents($job['events'], $line, FILE_APPEND | LOCK_EX);
    });
}
Http::preventStrayRequests();
Http::fake(ProviderRace::httpStubs($job['stubs']));

/** @var Egypay $egypay */
$egypay = $app->make(Egypay::class);
if ($job['paypal_keys']) {
    $egypay->setKeyStore(Providers::paypalTestKeys());
}
$payments = Payments::current();

// Barrier: announce readiness, then start together once the parent opens the gate.
touch("{$job['barrier']}.ready.{$job['index']}");
$deadline = hrtime(true) + 60_000_000_000;
while (! file_exists("{$job['barrier']}.go")) {
    if (hrtime(true) > $deadline) {
        fwrite(STDERR, "the barrier never opened\n");
        exit(2);
    }
    usleep(500);
}

$args = $job['args'];
try {
    $result = match ($job['op']) {
        'webhook' => ['status' => (new Webhooks($payments))->handle(
            (string) $args['driver'],
            new IncomingRequest('POST', (array) $args['headers'], [], (string) base64_decode((string) $args['body'], true)),
        )->status],
        'sync' => ['ok' => true, 'status' => 200, 'payment' => $payments->sync((string) $args['reference'])->status->value],
        'charge' => ['ok' => true, 'payment' => $payments->chargeSavedCard(
            (int) $args['card'],
            CheckoutRequest::make(new Money((int) $args['minor'], Currency::of((string) $args['currency'])))
                ->reference((string) $args['reference'])
                ->customer(Customer::fromArray((array) $args['customer'])),
        )->payment->status->value],
        default => throw new InvalidArgumentException("unknown operation `{$job['op']}`"),
    };
} catch (EgypayException $error) {
    // A racing inquiry may fail on a transient lock: reported, and counted as answered.
    $result = ['ok' => false, 'status' => $job['op'] === 'sync' ? 200 : null, 'error' => $error->errorCode, 'message' => $error->getMessage()];
} catch (Throwable $error) {
    if ($job['op'] !== 'sync') {
        throw $error;
    }
    $result = ['ok' => false, 'status' => 200, 'error' => $error::class, 'message' => $error->getMessage()];
}

foreach (Http::recorded()->all() as [$request]) {
    file_put_contents($job['requests'], json_encode(ProviderRace::describe($request), JSON_UNESCAPED_SLASHES)."\n", FILE_APPEND | LOCK_EX);
}

echo json_encode($result), "\n";
