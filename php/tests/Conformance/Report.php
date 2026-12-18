<?php

declare(strict_types=1);

namespace Egypay\Tests\Conformance;

use Egypay\Egypay;
use Egypay\Tests\Support\Paths;

/** Collects vector outcomes and writes build/conformance/vectors.json. */
final class Report
{
    /** @var array<string, true> */
    private static array $passed = [];

    /** @var array<string, string> */
    private static array $failed = [];

    public static function pass(string $id): void
    {
        self::$passed[$id] = true;
        unset(self::$failed[$id]);
    }

    public static function fail(string $id, string $message): void
    {
        self::$failed[$id] = $message;
    }

    public static function write(): void
    {
        if (self::$passed === [] && self::$failed === []) {
            return;
        }
        $dir = Paths::report();
        if (! is_dir($dir)) {
            mkdir($dir, 0777, true);
        }
        $passed = array_keys(self::$passed);
        sort($passed);
        $failed = [];
        foreach (self::$failed as $id => $message) {
            $failed[] = ['id' => $id, 'message' => $message];
        }
        $operations = Dispatcher::operations();
        sort($operations);
        $report = [
            'impl' => 'php',
            'impl_version' => Egypay::VERSION,
            'spec' => Egypay::SPEC_VERSION,
            'operations' => $operations,
            'passed' => $passed,
            'failed' => $failed,
        ];
        file_put_contents($dir.'/vectors.json', json_encode($report, JSON_PRETTY_PRINT | JSON_UNESCAPED_SLASHES)."\n");
    }
}
