<?php

declare(strict_types=1);

namespace Egypay\Tests\Conformance;

use Closure;

/**
 * The operation registry: `spec/behaviour/operations.md`. Each file under Operations/ returns
 * `operation => fn (array $input, mixed $inputObjects, TestCase $test): mixed`, the actual value
 * in the vector encoding.
 */
final class Dispatcher
{
    /** @var array<string, Closure>|null */
    private static ?array $operations = null;

    /** @return array<string, Closure> */
    private static function all(): array
    {
        if (self::$operations === null) {
            self::$operations = [];
            foreach (glob(__DIR__.'/Operations/*.php') ?: [] as $file) {
                if (str_starts_with(basename($file), '._')) {
                    continue;
                }
                foreach (require $file as $name => $operation) {
                    self::$operations[$name] = $operation;
                }
            }
        }

        return self::$operations;
    }

    /** @return list<string> */
    public static function operations(): array
    {
        return array_keys(self::all());
    }

    public static function has(string $operation): bool
    {
        return isset(self::all()[$operation]);
    }

    public static function run(string $operation, array $input, mixed $inputObjects, mixed $test): mixed
    {
        return (self::all()[$operation])($input, $inputObjects, $test);
    }
}
