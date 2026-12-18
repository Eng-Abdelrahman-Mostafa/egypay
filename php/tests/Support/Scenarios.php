<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

/** Writes one report fragment per passed scenario: build/conformance/scenarios/<id>.json. */
final class Scenarios
{
    public static function passed(string $id): void
    {
        $dir = Paths::report().'/scenarios';
        if (! is_dir($dir)) {
            mkdir($dir, 0777, true);
        }
        file_put_contents("{$dir}/{$id}.json", json_encode(['scenarios_passed' => [$id]])."\n");
    }
}
