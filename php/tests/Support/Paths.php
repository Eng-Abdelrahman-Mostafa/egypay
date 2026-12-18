<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

final class Paths
{
    /** The package root (php/). */
    public static function package(): string
    {
        return dirname(__DIR__, 2);
    }

    /** The specification: `EGYPAY_SPEC_DIR`, or the monorepo's spec/ next to php/. */
    public static function spec(): ?string
    {
        $dir = getenv('EGYPAY_SPEC_DIR') ?: self::package().'/../spec';

        return is_dir($dir) ? (string) realpath($dir) : null;
    }

    /** Where the conformance report fragments go. */
    public static function report(): string
    {
        return getenv('EGYPAY_CONFORMANCE_DIR') ?: self::package().'/build/conformance';
    }

    /** A provider fixture's bytes (`paymob/intention.json`). */
    public static function fixture(string $path): string
    {
        $file = (self::spec() ?? self::package().'/resources/fixtures/..').'/fixtures/'.$path;
        if (! is_file($file)) {
            $file = self::package().'/resources/fixtures/'.$path;
        }

        return (string) file_get_contents($file);
    }
}
