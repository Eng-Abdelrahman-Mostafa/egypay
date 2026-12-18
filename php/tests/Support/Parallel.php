<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Gateway\IncomingRequest;
use PHPUnit\Framework\Assert;
use RuntimeException;
use Symfony\Component\Process\Process;

/**
 * Runs egypay operations in parallel OS processes (tests/Support/worker.php) against the scenario
 * database: every worker boots the package, then all start together at a barrier.
 */
final class Parallel
{
    /** The engines a concurrency scenario runs on: a server engine, skipped (or failed under EGYPAY_TEST_STRICT) when not configured. */
    public const ENGINES = ['mysql', 'postgres'];

    /** @var array<string, list<string>> scenario id => engines it passed on */
    private static array $passed = [];

    private static ?string $sink = null;

    /** @var list<string> the job directories of this scenario */
    private static array $dirs = [];

    /** Skip (or fail, under EGYPAY_TEST_STRICT) when `$engine`'s server is not configured. */
    public static function requireEngine(string $engine): void
    {
        if (Schema::reachable($engine)) {
            return;
        }
        $variable = 'EGYPAY_TEST_'.strtoupper($engine).'_URL';
        if (getenv('EGYPAY_TEST_STRICT')) {
            Assert::fail("{$engine} is required: set {$variable}");
        }
        Assert::markTestSkipped("no {$engine} server (set {$variable})");
    }

    /** Record that scenario `$id` passed on `$engine`; written once it passed on every engine. */
    public static function passedOn(string $id, string $engine): void
    {
        self::$passed[$id][] = $engine;
        if (array_diff(self::ENGINES, self::$passed[$id]) === []) {
            Scenarios::passed($id);
        }
    }

    /** A webhook operation for the worker. @return array{op: string, args: array<string, mixed>} */
    public static function webhook(string $driver, IncomingRequest $request, array $fakes = ['fake']): array
    {
        return ['op' => 'webhook', 'args' => ['driver' => $driver, 'headers' => $request->headers, 'body' => $request->body, 'fakes' => $fakes]];
    }

    /** An inquiry (sync) operation, with the provider reporting `$status`. @return array{op: string, args: array<string, mixed>} */
    public static function sync(string $reference, string $status): array
    {
        return ['op' => 'sync', 'args' => ['reference' => $reference, 'provider_status' => $status]];
    }

    /** A refund operation. @return array{op: string, args: array<string, mixed>} */
    public static function refund(string $reference, int $minor, string $refundReference): array
    {
        return ['op' => 'refund', 'args' => ['reference' => $reference, 'amount' => $minor, 'refund_reference' => $refundReference, 'provider_status' => 'paid']];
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
        $dir = sys_get_temp_dir().'/egypay_parallel_'.getmypid().'_'.bin2hex(random_bytes(4));
        mkdir($dir);
        self::$dirs[] = $dir;
        $barrier = "{$dir}/barrier";
        self::$sink ??= "{$dir}/events.jsonl";
        $processes = [];
        foreach ($operations as $index => $operation) {
            $file = "{$dir}/job{$index}.json";
            file_put_contents($file, json_encode([
                'connection' => config("database.connections.{$connection}"),
                'egypay' => config('egypay'),
                'barrier' => $barrier,
                'index' => $index,
                'sink' => self::$sink,
            ] + $operation, JSON_THROW_ON_ERROR));
            $process = new Process([PHP_BINARY, __DIR__.'/worker.php', $file], Paths::package());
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

    /** How many events of `$class` the workers dispatched, plus the parent's. */
    public static function dispatched(string $class): int
    {
        $count = count(Runtime::dispatched($class));
        if (self::$sink !== null && is_file(self::$sink)) {
            foreach (file(self::$sink, FILE_IGNORE_NEW_LINES | FILE_SKIP_EMPTY_LINES) ?: [] as $line) {
                $event = json_decode($line, true);
                if (is_array($event) && $event['event'] === $class) {
                    $count++;
                }
            }
        }

        return $count;
    }

    /** Forget the worker events of the previous scenario and remove its job files. */
    public static function reset(): void
    {
        foreach (self::$dirs as $dir) {
            foreach (glob("{$dir}/*") ?: [] as $file) {
                @unlink($file);
            }
            @rmdir($dir);
        }
        self::$dirs = [];
        self::$sink = null;
    }
}
