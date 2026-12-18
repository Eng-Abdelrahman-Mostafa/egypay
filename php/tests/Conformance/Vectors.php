<?php

declare(strict_types=1);

namespace Egypay\Tests\Conformance;

use Egypay\Tests\Support\Paths;
use stdClass;
use Symfony\Component\Yaml\Yaml;

/** Loads every vector case under spec/vectors/ and the PHP exemptions. */
final class Vectors
{
    /** @var array<string, array{id: string, operation: string, file: string, index: int}>|null */
    private static ?array $cases = null;

    /** @var array<string, array{input: mixed, expected: mixed}> */
    private static array $loaded = [];

    /** @var list<array{ids: list<string>, status: string}>|null */
    private static ?array $exemptions = null;

    /** @return array<string, array{id: string, operation: string, file: string, index: int}> */
    public static function cases(): array
    {
        if (self::$cases !== null) {
            return self::$cases;
        }
        self::$cases = [];
        $spec = Paths::spec();
        if ($spec === null) {
            return self::$cases;
        }
        $iterator = new \RecursiveIteratorIterator(new \RecursiveDirectoryIterator($spec.'/vectors', \FilesystemIterator::SKIP_DOTS));
        $files = [];
        foreach ($iterator as $file) {
            if ($file->isFile() && str_ends_with($file->getFilename(), '.json') && ! str_starts_with($file->getFilename(), '._')) {
                $files[] = $file->getPathname();
            }
        }
        sort($files);
        foreach ($files as $path) {
            $suite = json_decode((string) file_get_contents($path), true, 512, JSON_THROW_ON_ERROR);
            foreach ($suite['cases'] as $index => $case) {
                self::$cases[$case['id']] = [
                    'id' => $case['id'],
                    'operation' => $case['operation'] ?? $suite['operation'],
                    'file' => $path,
                    'index' => $index,
                ];
            }
        }

        return self::$cases;
    }

    /** The case's input (arrays) and expected value (objects kept apart from lists). */
    public static function load(string $id): array
    {
        $case = self::cases()[$id];
        if (! isset(self::$loaded[$case['file']])) {
            $text = (string) file_get_contents($case['file']);
            self::$loaded[$case['file']] = [
                'arrays' => json_decode($text, true, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING),
                'objects' => json_decode($text, false, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING),
            ];
        }
        $suite = self::$loaded[$case['file']];

        return [
            'input' => $suite['arrays']['cases'][$case['index']]['input'],
            'input_objects' => $suite['objects']->cases[$case['index']]->input,
            'expected' => $suite['objects']->cases[$case['index']]->expected,
        ];
    }

    /** Whether spec/parity/php.yaml exempts the id (it is expected not to pass yet). */
    public static function exempted(string $id): bool
    {
        if (self::$exemptions === null) {
            self::$exemptions = [];
            $file = Paths::spec().'/parity/php.yaml';
            if (is_file($file)) {
                $document = Yaml::parseFile($file);
                foreach ($document['exemptions'] ?? [] as $entry) {
                    self::$exemptions[] = ['ids' => (array) $entry['ids'], 'status' => (string) $entry['status']];
                }
            }
        }
        foreach (self::$exemptions as $entry) {
            foreach ($entry['ids'] as $pattern) {
                if (fnmatch($pattern, $id, FNM_NOESCAPE)) {
                    return true;
                }
            }
        }

        return false;
    }

    /** A dataset of every case id, for Pest. */
    public static function dataset(): array
    {
        $out = [];
        foreach (array_keys(self::cases()) as $id) {
            $out[$id] = [$id];
        }

        return $out;
    }
}
