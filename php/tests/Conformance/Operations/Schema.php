<?php

declare(strict_types=1);

use Egypay\Tests\Support\Schema;

/*
 * db.schema: migrate a fresh database on the engine and read its catalogue. The MySQL and
 * Postgres cases need a server (EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL); without one
 * they are skipped, so they are never reported as passed.
 */
return [
    'db.schema' => function (array $input, mixed $objects, $test) {
        $engine = $input['engine'];
        if (! Schema::reachable($engine) && ! getenv('EGYPAY_TEST_STRICT')) {
            $test->markTestSkipped("no {$engine} server (set EGYPAY_TEST_".strtoupper($engine === 'postgres' ? 'postgres' : $engine).'_URL)');
        }

        return Schema::snapshot($engine);
    },
];
