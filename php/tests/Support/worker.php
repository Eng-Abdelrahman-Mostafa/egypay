<?php

declare(strict_types=1);

/*
 * One concurrency worker: boots the package against the test database named in the job file,
 * waits at the barrier, performs one operation and prints its outcome as JSON. Events it
 * dispatches are appended to the shared sink file.
 *
 * Usage: php worker.php <job.json>
 */

use Egypay\Config\EgypayConfig;
use Egypay\Drivers\FakeGateway;
use Egypay\Egypay;
use Egypay\EgypayServiceProvider;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use Orchestra\Testbench\Foundation\Application;

require dirname(__DIR__, 2).'/vendor/autoload.php';

/** @var array{connection: array<string, mixed>, egypay: array<string, mixed>, barrier: string, index: int, sink: string, op: string, args: array<string, mixed>} $job */
$job = json_decode((string) file_get_contents($argv[1]), true, 512, JSON_THROW_ON_ERROR);

$app = Application::create(options: ['extra' => ['providers' => [EgypayServiceProvider::class]]]);
$app['config']->set('app.key', 'base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=');
$app['config']->set('database.connections.worker', $job['connection']);
$app['config']->set('database.default', 'worker');
$app['config']->set('cache.default', 'array');
$app['config']->set('queue.default', 'sync');
$app['config']->set('egypay', $job['egypay']);
$app->forgetInstance(EgypayConfig::class);
$app->forgetInstance(Egypay::class);
DB::setDefaultConnection('worker');
DB::connection('worker')->getPdo();

foreach (Runtime::EVENTS as $class) {
    Event::listen($class, function (object $event) use ($job): void {
        $payment = property_exists($event, 'payment') ? $event->payment : null;
        $line = json_encode(['event' => $event::class, 'reference' => $payment?->reference])."\n";
        file_put_contents($job['sink'], $line, FILE_APPEND | LOCK_EX);
    });
}

/** @var Egypay $egypay */
$egypay = $app->make(Egypay::class);
foreach ((array) ($job['args']['fakes'] ?? ['fake']) as $name) {
    $fake = $egypay->fake((string) $name);
    if ($fake instanceof FakeGateway && isset($job['args']['provider_status'], $job['args']['reference'])) {
        $fake->setStatus((string) $job['args']['reference'], PaymentStatus::from((string) $job['args']['provider_status']));
    }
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
            new IncomingRequest('POST', (array) $args['headers'], [], (string) $args['body']),
        )->status],
        'sync' => ['status' => 200, 'payment' => $payments->sync((string) $args['reference'])->status->value],
        'refund' => ['ok' => true, 'refund' => $payments->refund(
            (string) $args['reference'],
            new RefundRequest(Money::egp((int) $args['amount']), null, (string) $args['refund_reference']),
        )->status],
        default => throw new InvalidArgumentException("unknown operation `{$job['op']}`"),
    };
} catch (EgypayException $error) {
    $result = ['ok' => false, 'error' => $error->errorCode, 'message' => $error->getMessage()];
}

echo json_encode($result), "\n";
