<?php

declare(strict_types=1);

use Egypay\Tests\Conformance\Compare;
use Egypay\Tests\Conformance\Dispatcher;
use Egypay\Tests\Conformance\Report;
use Egypay\Tests\Conformance\Vectors;
use PHPUnit\Framework\SkippedTest;

afterAll(fn () => Report::write());

/*
 * The conformance runner (spec/behaviour/vectors.md): every case of every suite under
 * spec/vectors/ is dispatched on its operation and compared with its expected value as JSON. A
 * case exempted in spec/parity/php.yaml that fails is skipped (it is known not to pass yet); a
 * case that passes is reported as passed, so the parity gate flags the stale exemption.
 */
test('vector', function (string $id) {
    $case = Vectors::cases()[$id];
    $vector = Vectors::load($id);
    $exempted = Vectors::exempted($id);
    try {
        if (! Dispatcher::has($case['operation'])) {
            throw new RuntimeException("unknown operation {$case['operation']}");
        }
        $actual = Compare::normalize(Dispatcher::run($case['operation'], $vector['input'], $vector['input_objects'], $this));
        $difference = Compare::diff($actual, $vector['expected']);
    } catch (SkippedTest $skipped) {
        throw $skipped;
    } catch (Throwable $error) {
        $difference = get_class($error).': '.$error->getMessage().' @ '.basename($error->getFile()).':'.$error->getLine();
    }
    if ($difference === null) {
        Report::pass($id);
        expect(true)->toBeTrue();

        return;
    }
    if ($exempted) {
        $this->markTestSkipped("exempted (todo): {$difference}");
    }
    Report::fail($id, $difference);
    $this->fail($difference);
})->with(Vectors::dataset());
