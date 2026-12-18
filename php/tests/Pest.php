<?php

declare(strict_types=1);

use Egypay\Tests\Support\Scenarios;
use Egypay\Tests\TestCase;
use Pest\PendingCalls\TestCall;
use Pest\Support\HigherOrderTapProxy;

uses(TestCase::class)->in('Conformance', 'Feature', 'Unit');

/**
 * A test that proves a conformance scenario (`spec/scenarios/*.yaml`). When it passes, the id is
 * written to the conformance report; a skipped or failing test writes nothing.
 */
function scenario(string $id, string $title, Closure $test): TestCall|HigherOrderTapProxy
{
    return test("{$id}: {$title}", function () use ($id, $test) {
        $result = $test->call($this);
        Scenarios::passed($id);

        return $result;
    });
}
