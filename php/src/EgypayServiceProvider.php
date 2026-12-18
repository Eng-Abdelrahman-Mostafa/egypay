<?php

declare(strict_types=1);

namespace Egypay;

use Illuminate\Support\ServiceProvider;

/**
 * egypay for Laravel.
 *
 * The PHP implementation is in progress: this release only reserves the package. It implements
 * the egypay specification (see Egypay::SPEC_VERSION) as it lands, tracked in spec/parity/PARITY.md
 * of the main repository.
 */
final class EgypayServiceProvider extends ServiceProvider
{
    public function register(): void
    {
    }
}
