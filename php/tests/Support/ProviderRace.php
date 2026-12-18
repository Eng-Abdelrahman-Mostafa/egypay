<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Checkout\Customer;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Money;
use Illuminate\Http\Client\Factory;
use Illuminate\Http\Client\Request;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Http;
use RuntimeException;
use Symfony\Component\Process\Process;

/**
 * Real drivers raced in parallel OS processes (tests/Support/provider_worker.php) against the
 * scenario database: every worker boots the package, answers the provider's API from the stubs it
 * is given, shares the parent's file cache, and starts at a barrier. The HTTP requests and events
 * of every worker are collected, so a scenario counts them across processes.
 */
final class ProviderRace
{
    private static ?string $dir = null;

    /** @var list<array{0: string, 1: int, 2: string}> (pattern, status, body) the workers answer with */
    private static array $stubs = [];

    private static bool $paypalKeys = false;

    /** Start a scenario: a fresh work directory, and a file cache in it shared with the workers. */
    public static function begin(): void
    {
        self::reset();
        self::$dir = sys_get_temp_dir().'/egypay_race_'.getmypid().'_'.bin2hex(random_bytes(4));
        mkdir(self::$dir.'/cache', 0777, true);
        config(['cache.stores.race' => ['driver' => 'file', 'path' => self::$dir.'/cache'], 'cache.default' => 'race']);
        Cache::setDefaultDriver('race');
    }

    /** Use the PayPal test certificate store (parent and workers). */
    public static function paypalKeys(): void
    {
        self::$paypalKeys = true;
        Runtime::egypay()->setKeyStore(Providers::paypalTestKeys());
    }

    /**
     * Answer the provider's API, in the parent and in the workers, from the recorded fixtures
     * ({@see Providers::stubs()}); `$answers` (pattern => [status, body]) win.
     *
     * @param  array<string, array<string, string>>  $replace
     * @param  array<string, array{0: int, 1: mixed}>  $answers
     */
    public static function fake(string $driver, array $replace = [], array $answers = []): void
    {
        $stubs = [];
        foreach ($answers as $pattern => [$status, $body]) {
            $stubs[] = [$pattern, $status, is_string($body) ? $body : json_encode($body, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES)];
        }
        $folder = $driver === 'paymob_legacy' ? 'paymob' : $driver;
        foreach (Providers::fixtures() as [$path, $pattern]) {
            if (str_starts_with($path, "{$folder}/") && ! array_key_exists($pattern, $answers)) {
                $stubs[] = [$pattern, 200, strtr(Providers::text($path), $replace[$path] ?? [])];
            }
        }
        self::$stubs = $stubs;
        Http::swap(new Factory(app('events')));
        Http::preventStrayRequests();
        Http::fake(self::httpStubs($stubs));
    }

    /**
     * @param  list<array{0: string, 1: int, 2: string}>  $stubs
     * @return array<string, mixed>
     */
    public static function httpStubs(array $stubs): array
    {
        $fake = [];
        foreach ($stubs as [$pattern, $status, $body]) {
            $fake[$pattern] = Http::response($body, $status, ['Content-Type' => 'application/json']);
        }

        return $fake;
    }

    /**
     * A webhook delivered to `$driver`.
     *
     * @return array{op: string, args: array<string, mixed>}
     */
    public static function webhook(string $driver, IncomingRequest $request): array
    {
        return ['op' => 'webhook', 'args' => ['driver' => $driver, 'headers' => $request->headers, 'body' => base64_encode($request->body)]];
    }

    /**
     * An inquiry; its errors are reported, not thrown.
     *
     * @return array{op: string, args: array<string, mixed>}
     */
    public static function sync(string $reference): array
    {
        return ['op' => 'sync', 'args' => ['reference' => $reference]];
    }

    /**
     * A saved card's charge.
     *
     * @return array{op: string, args: array<string, mixed>}
     */
    public static function charge(int $card, string $reference, Money $amount, Customer $customer): array
    {
        return ['op' => 'charge', 'args' => ['card' => $card, 'reference' => $reference, 'minor' => $amount->minor, 'currency' => $amount->currency->code, 'customer' => $customer->toArray()]];
    }

    /**
     * `$request` delivered to `$driver` 16 times at once, one in four running an inquiry instead
     * (the reference implementation's race): every delivery must be acknowledged.
     *
     * @return list<array<string, mixed>>
     */
    public static function raceWebhooks(string $connection, string $driver, IncomingRequest $request, string $reference, int $parallel = 16): array
    {
        $operations = [];
        for ($n = 0; $n < $parallel; $n++) {
            $operations[] = $n % 4 === 3 ? self::sync($reference) : self::webhook($driver, $request);
        }

        return self::run($connection, $operations);
    }

    /**
     * Run every operation in its own process, all released together; returns each worker's
     * decoded result in order.
     *
     * @param  list<array{op: string, args: array<string, mixed>}>  $operations
     * @return list<array<string, mixed>>
     */
    public static function run(string $connection, array $operations): array
    {
        $dir = self::$dir ?? throw new RuntimeException('call ProviderRace::begin() first');
        $barrier = "{$dir}/barrier_".bin2hex(random_bytes(4));
        $processes = [];
        foreach ($operations as $index => $operation) {
            $file = "{$dir}/job_".basename($barrier)."_{$index}.json";
            file_put_contents($file, json_encode([
                'connection' => config("database.connections.{$connection}"),
                'egypay' => config('egypay'),
                'cache' => "{$dir}/cache",
                'stubs' => self::$stubs,
                'paypal_keys' => self::$paypalKeys,
                'barrier' => $barrier,
                'index' => $index,
                'events' => "{$dir}/events.jsonl",
                'requests' => "{$dir}/requests.jsonl",
            ] + $operation, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES));
            $process = new Process([PHP_BINARY, __DIR__.'/provider_worker.php', $file], Paths::package());
            $process->setTimeout(120);
            $process->start();
            $processes[] = $process;
        }
        $deadline = hrtime(true) + 90_000_000_000;
        while (count(glob("{$barrier}.ready.*") ?: []) < count($processes)) {
            foreach ($processes as $process) {
                if (! $process->isRunning() && ! $process->isSuccessful()) {
                    throw new RuntimeException('a worker failed to boot: '.$process->getErrorOutput().$process->getOutput());
                }
            }
            if (hrtime(true) > $deadline) {
                throw new RuntimeException('the workers never became ready');
            }
            usleep(2000);
        }
        touch("{$barrier}.go");
        $results = [];
        foreach ($processes as $process) {
            $process->wait();
            if (! $process->isSuccessful()) {
                throw new RuntimeException('a worker failed: '.$process->getErrorOutput().$process->getOutput());
            }
            $lines = array_values(array_filter(explode("\n", trim($process->getOutput()))));
            $results[] = (array) json_decode((string) end($lines), true, 512, JSON_THROW_ON_ERROR);
        }

        return $results;
    }

    /** How many events of `$class` the workers and the parent dispatched. */
    public static function dispatched(string $class): int
    {
        $count = count(Runtime::dispatched($class));
        foreach (self::lines('events.jsonl') as $event) {
            if ($event['event'] === $class) {
                $count++;
            }
        }

        return $count;
    }

    /**
     * The HTTP requests the parent and the workers sent, oldest first within each process, as
     * `['method' => …, 'url' => …, 'headers' => [lower-case name => value], 'body' => …]`.
     *
     * @return list<array{method: string, url: string, headers: array<string, string>, body: string}>
     */
    public static function requests(): array
    {
        $requests = array_values(array_map(fn (array $pair) => self::describe($pair[0]), Http::recorded()->all()));
        foreach (self::lines('requests.jsonl') as $line) {
            $headers = [];
            foreach ((array) ($line['headers'] ?? []) as $name => $value) {
                $headers[(string) $name] = is_scalar($value) ? (string) $value : '';
            }
            $requests[] = [
                'method' => is_string($line['method'] ?? null) ? $line['method'] : '',
                'url' => is_string($line['url'] ?? null) ? $line['url'] : '',
                'headers' => $headers,
                'body' => is_string($line['body'] ?? null) ? $line['body'] : '',
            ];
        }

        return $requests;
    }

    /** @return list<array{method: string, url: string, headers: array<string, string>, body: string}> the requests whose URL satisfies `$match` */
    public static function sent(callable $match): array
    {
        return array_values(array_filter(self::requests(), fn (array $request) => $match($request['url'], $request)));
    }

    /** @return array{method: string, url: string, headers: array<string, string>, body: string} */
    public static function describe(Request $request): array
    {
        $headers = [];
        foreach ($request->headers() as $name => $values) {
            $headers[strtolower((string) $name)] = implode(', ', (array) $values);
        }

        return ['method' => $request->method(), 'url' => $request->url(), 'headers' => $headers, 'body' => $request->body()];
    }

    /** Remove the work directory of the previous scenario. */
    public static function reset(): void
    {
        if (self::$dir !== null) {
            self::remove(self::$dir);
        }
        self::$dir = null;
        self::$stubs = [];
        self::$paypalKeys = false;
    }

    /** @return list<array<string, mixed>> */
    private static function lines(string $name): array
    {
        $file = self::$dir === null ? null : self::$dir.'/'.$name;
        if ($file === null || ! is_file($file)) {
            return [];
        }
        $lines = [];
        foreach (file($file, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES) ?: [] as $line) {
            $decoded = json_decode($line, true);
            if (is_array($decoded)) {
                $lines[] = $decoded;
            }
        }

        return $lines;
    }

    private static function remove(string $path): void
    {
        if (is_dir($path)) {
            foreach (scandir($path) ?: [] as $entry) {
                if ($entry !== '.' && $entry !== '..') {
                    self::remove("{$path}/{$entry}");
                }
            }
            @rmdir($path);
        } elseif (file_exists($path)) {
            @unlink($path);
        }
    }
}
